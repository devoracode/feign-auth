package io.github.devoracode.feignauth.feign;

import feign.FeignException;
import feign.Request;
import feign.Response;
import feign.RetryableException;
import feign.codec.ErrorDecoder;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import io.github.devoracode.feignauth.support.AuthType;
import io.github.devoracode.feignauth.support.PathUtils;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.Assert;

import java.util.Collection;
import java.util.Date;
import java.util.Map;

/**
 * 处理 Feign 请求的 HTTP 错误响应，包括在 token 过期状态码下淘汰
 * OAuth2 令牌缓存，并为常见 HTTP 错误生成清晰的错误信息。
 *
 * @author devoracode
 * @since 1.0.0
 */
@Slf4j
public final class FeignAuthStatusHandler implements ErrorDecoder {

	private final ServiceMatcher serviceMatcher;

	private final TokenFetcher tokenFetcher;

	private final ErrorDecoder defaultErrorDecoder = new ErrorDecoder.Default();

	public FeignAuthStatusHandler(ServiceMatcher serviceMatcher, TokenFetcher tokenFetcher) {
		Assert.notNull(serviceMatcher, "serviceMatcher must not be null");
		Assert.notNull(tokenFetcher, "tokenFetcher must not be null");
		this.serviceMatcher = serviceMatcher;
		this.tokenFetcher = tokenFetcher;
	}

	/**
	 * 处理 HTTP 错误响应。
	 * <p>检测到 OAuth2 令牌过期时，先淘汰缓存的令牌；成功后返回
	 * {@link RetryableException}，由重试器决定是否重放请求。未淘汰到令牌时，返回
	 * 不可重试的错误。对于其他 4xx/5xx 状态码，返回带有
	 * 描述信息的 {@link FeignAuthTokenException}；其余响应交由 Feign 的默认解码器。
	 * <p>例：{@code handler.decode("OrderClient#list()", response)}。
	 * @param methodKey Feign 方法键（用于构造 cause 异常）
	 * @param response Feign 响应
	 * @return 需要向上抛出的异常
	 */
	@Override
	public Exception decode(String methodKey, Response response) {
		if (response == null || response.request() == null) {
			return this.defaultErrorDecoder.decode(methodKey, response);
		}

		int status = response.status();
		ResolvedRequest request = ResolvedRequest.from(response.request());
		ResolvedService resolved = (request != null)
				? this.serviceMatcher.match(request.getBaseUrl(), request.getRequestPath()) : null;
		// 认证类型只解析一次：下面的判定原本会把 isOAuth2() 连调三次，每次都重扫一遍枚举
		AuthType authType = authTypeOf(resolved);

		FeignAuthProperties.Auth auth = authOf(resolved);
		ResponseBodyReader.BodyPreview bodyPreview =
				ExpiredTokenDetector.needsBody(auth, authType, status) && response.body() != null
						? ResponseBodyReader.read(response.body()) : null;
		byte[] completeBody = (bodyPreview != null && bodyPreview.isComplete())
				? bodyPreview.getBytes() : null;

		// 检查 token 是否过期（HTTP 状态码或响应体状态）
		Integer detectedStatus = ExpiredTokenDetector.detect(auth, status, completeBody);
		if (detectedStatus != null && authType == AuthType.OAUTH2) {
			return handleExpiredToken(methodKey, response, resolved, request, detectedStatus, bodyPreview);
		}

		Response errorResponse = ResponseBodyReader.bounded(response, bodyPreview);
		if (status < 400) {
			return this.defaultErrorDecoder.decode(methodKey, errorResponse);
		}

		String serviceName = (resolved != null) ? resolved.getServiceName() : "unknown";
		return remoteFailure(methodKey, errorResponse, serviceName, status);
	}

	/** 确认原请求令牌后才驱逐，缓存已刷新时也允许重放。 */
	private Exception handleExpiredToken(String methodKey, Response response, ResolvedService resolved,
			ResolvedRequest request, Integer detectedStatus, ResponseBodyReader.BodyPreview bodyPreview) {

		FeignAuthProperties.Auth auth = authOf(resolved);
		if (authHeaderOverridden(auth)) {
			// 同名静态头会覆盖认证值：最终请求里根本没有缓存令牌，按值驱逐必然落空，
			// 更不能据此判定「别处已刷新」——重放只会再发一次同样的请求
			String message = failureMessage(resolved.getServiceName(), detectedStatus,
					"OAuth2 token eviction skipped (auth header overridden by static request-headers),"
							+ " request not retried");
			if (log.isWarnEnabled()) {
				log.warn(message);
			}
			return remoteError(methodKey, ResponseBodyReader.bounded(response, bodyPreview), message);
		}
		String usedToken = usedAccessToken(response.request(), auth);
		if (usedToken == null) {
			String message = failureMessage(resolved.getServiceName(), detectedStatus,
					"OAuth2 token eviction skipped (request token unavailable), request not retried");
			if (log.isWarnEnabled()) {
				log.warn(message);
			}
			return remoteError(methodKey, ResponseBodyReader.bounded(response, bodyPreview), message);
		}
		TokenFetcher.EvictionOutcome outcome = this.tokenFetcher.invalidateToken(resolved.getServiceName(),
				resolved.routePathOr(request.getRequestPath()), usedToken);
		if (outcome == TokenFetcher.EvictionOutcome.REFRESHED_ELSEWHERE) {
			// 缓存里已是别的线程刷新的新令牌：不驱逐、也不进入重放循环，但这次请求仍值得用新令牌重放一次
			String message = failureMessage(resolved.getServiceName(), detectedStatus,
					"OAuth2 token already refreshed elsewhere");
			if (log.isWarnEnabled()) {
				log.warn(message);
			}
			return retryable(response, message);
		}
		if (outcome != TokenFetcher.EvictionOutcome.EVICTED) {
			// 冷却期内不再清缓存重试：持续 401 说明新令牌同样被拒，重试只会放大请求量
			String message = failureMessage(resolved.getServiceName(), detectedStatus,
					"OAuth2 token eviction skipped (cooldown or cache empty), request not retried");
			if (log.isWarnEnabled()) {
				log.warn(message);
			}
			return remoteError(methodKey, ResponseBodyReader.bounded(response, bodyPreview), message);
		}
		String message = failureMessage(resolved.getServiceName(), detectedStatus, "OAuth2 token cache evicted");
		if (log.isWarnEnabled()) {
			log.warn(message);
		}
		return retryable(response, message);
	}

	/**
	 * 静态 {@code request-headers} 是否与认证头同名。
	 *
	 * <p>同名时拦截器会先写认证值、再被静态值覆盖（README「写入次序」），
	 * 最终请求头里的值并非令牌缓存发出的令牌，不能拿来驱逐。
	 */
	private static boolean authHeaderOverridden(FeignAuthProperties.Auth auth) {
		if (auth == null || auth.getRequestHeaders() == null) {
			return false;
		}
		String headerName = auth.resolveHeaderName();
		for (Map.Entry<String, String> configured : auth.getRequestHeaders().entrySet()) {
			// 值为 null 的条目会被 HeaderManager 跳过，不会真正覆盖认证头
			if (configured.getValue() != null && headerName.equalsIgnoreCase(configured.getKey())) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 读取本次请求实际发出的令牌，用于按值驱逐。
	 *
	 * <p>取的是<b>最终</b> {@code Response.request()} 的头：经过拦截器与定制器之后的值才真正发往远端。
	 * 缺少头、存在多个值、前缀不匹配或值为空白时返回 {@code null}。
	 */
	private static String usedAccessToken(Request request, FeignAuthProperties.Auth auth) {
		if (request == null || auth == null || request.headers() == null) {
			return null;
		}
		String headerValue = null;
		String headerName = auth.resolveHeaderName();
		for (Map.Entry<String, Collection<String>> header : request.headers().entrySet()) {
			if (headerName.equalsIgnoreCase(header.getKey())) {
				Collection<String> values = header.getValue();
				if (headerValue != null || values == null || values.size() != 1) {
					return null;
				}
				headerValue = values.iterator().next();
				if (StringUtils.isBlank(headerValue)) {
					return null;
				}
			}
		}
		if (headerValue == null) {
			return null;
		}
		// 与注入侧同一口径：纯空白前缀视为未配置，非空白前缀原样保留（"Bearer " 的尾随空格有意义）
		String prefix = auth.effectiveTokenPrefix();
		if (!headerValue.startsWith(prefix)) {
			return null;
		}
		String token = headerValue.substring(prefix.length());
		return StringUtils.isBlank(token) ? null : token;
	}

	/**
	 * 令牌过期重放：使用 Starter 的异常标记区分传输失败，并把 retryAfter 设为当前时刻，
	 * 让 Feign Retryer.Default 不再额外等待。异常本体的状态码是 HTTP 状态码：业务状态码
	 * （来自 response-status-field）只出现在消息里，否则 e.status() 返回业务码、
	 * cause.status() 返回 HTTP 码，两者对不上。
	 */
	private static RetryableException retryable(Response response, String message) {
		return new FeignAuthRetryableException(response.status(), message, response.request().httpMethod(), new Date(),
				response.request());
	}

	/** 远程错误的对外说明：异常类型与文案都属于契约，新增状态码只需要往表里加一行。 */
	private static FeignAuthTokenException remoteFailure(String methodKey, Response response, String serviceName,
			int status) {
		return remoteError(methodKey, response, failureMessage(serviceName, status, adviceFor(status)));
	}

	/**
	 * 远端错误：cause 仍是 Feign 按状态码构造的 {@code FeignException}（保持 {@code getCause()} 的
	 * 既有行为），异常本体再带上状态码、请求与响应正文——使用方的 {@code catch (FeignException)}、
	 * {@code e.status()}、{@code e.request()}、{@code e.contentUTF8()} 都能直接用。
	 *
	 * <p>状态码取自 {@code response.status()}，即 <b>HTTP 状态码</b>：判定令牌过期时命中的
	 * 业务状态码（来自 {@code response-status-field}，如 10001）只保留在消息里。否则
	 * {@code e.status()} 返回业务码、{@code e.getCause().status()} 返回 HTTP 码，两者对不上，
	 * 使用方按 {@code e.status()} 分支的逻辑会走错分支。
	 */
	private static FeignAuthTokenException remoteError(String methodKey, Response response, String message) {
		FeignException cause = FeignException.errorStatus(methodKey, response);
		return new FeignAuthTokenException(response.status(), message, cause.request(), cause, bodyOf(cause));
	}

	/**
	 * 取出远端响应正文。
	 *
	 * <p>走 {@code responseBody()} 而不是已废弃的 {@code content()}。缓冲区可能是只读的、也可能
	 * 是切片：{@code array()} 在前者上抛 {@code ReadOnlyBufferException}，在后者上返回整个底层
	 * 数组（含切片之前的字节）。按 {@code remaining()} 取长度并复制，位置与长度都不会失真。
	 */
	private static byte[] bodyOf(FeignException cause) {
		return cause.responseBody()
				.map(buffer -> {
					byte[] bytes = new byte[buffer.remaining()];
					buffer.duplicate().get(bytes);
					return bytes;
				})
				.orElse(null);
	}

	/** 组装包含逻辑服务名、状态和排查提示的异常消息。 */
	private static String failureMessage(String serviceName, int status, String advice) {
		return "FeignAuth: service '" + serviceName + "' returned " + status + ", " + advice;
	}

	/** 对常见的远端状态码给出排查提示，其他状态按是否为服务端错误归类。 */
	private static String adviceFor(int status) {
		switch (status) {
		case 401:
			return "current credentials are not allowed to access this endpoint";
		case 403:
			return "the remote service explicitly rejected this request";
		case 404:
			return "the target resource or path does not exist";
		case 429:
			return "the remote service rate limit has been exceeded";
		default:
			return status >= 500 ? "the remote service is temporarily unavailable"
					: "request failed on the remote side";
		}
	}

	/**
	 * resolved → service → auth 三段判空原本在四个调用点各写一遍，收敛到这里。
	 * 任一段缺失都按「该服务没有可读的 auth 配置」处理，返回 null 后由各调用方决定后果。
	 */
	private static FeignAuthProperties.Auth authOf(ResolvedService resolved) {
		if (resolved == null || resolved.getService() == null) {
			return null;
		}
		return resolved.getService().getAuth();
	}

	/** 安全解析匹配服务的鉴权类型，允许未匹配或缺少鉴权配置。 */
	private static AuthType authTypeOf(ResolvedService resolved) {
		FeignAuthProperties.Auth auth = authOf(resolved);
		return (auth == null) ? null : AuthType.from(auth.getType());
	}

	@Getter(AccessLevel.PACKAGE)
	static final class ResolvedRequest {

		private final String baseUrl;

		private final String requestPath;

		private ResolvedRequest(String baseUrl, String requestPath) {
			this.baseUrl = baseUrl;
			this.requestPath = requestPath;
		}

		/**
		 * 从发送后的最终 URL 提取路由信息；解析失败时记 WARN 并回退到普通错误处理。
		 * <p>例：{@code ResolvedRequest resolved = ResolvedRequest.from(request);}。
		 * @param request 已发出的请求
		 * @return 拆解出的路由信息；请求为空或 URL 无法解析时返回 {@code null}
		 */
		static ResolvedRequest from(Request request) {
			if (request == null || StringUtils.isBlank(request.url())) {
				return null;
			}
			PathUtils.RequestUrlParts urlParts = PathUtils.parseHttpUrl(request.url());
			if (urlParts == null) {
				// 最终 URL 无法解析（如路径里含未编码的空格/非 ASCII 字面量）时，不能把一次正常的 4xx
				// 变成解析异常：返回 null 走「未匹配服务」分支，仍会抛出 FeignAuthTokenException，
				// 只是不做令牌驱逐与重放
				if (log.isWarnEnabled()) {
					log.warn("FeignAuth: cannot parse request url '{}' for expired-token check", request.url());
				}
				return null;
			}
			return new ResolvedRequest(urlParts.getAuthority(), urlParts.getRequestPath());
		}

	}

}
