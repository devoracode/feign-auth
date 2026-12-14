package io.github.devoracode.feignauth.autoconfigure;

import feign.Request;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.support.CacheProvider;
import io.github.devoracode.feignauth.support.HttpMethods;
import io.github.devoracode.feignauth.support.HttpTimeouts;
import io.github.devoracode.feignauth.support.PathUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link FeignAuthProperties} 的启动期校验器：集中配置键、取值范围与告警文案，属性类只保留 schema。
 *
 * @author devoracode
 * @since 2.3.0
 */
@Slf4j
final class FeignAuthPropertiesValidator {

	private static final String HTTP_PREFIX = "feign-auth.http.";

	private static final String CACHE_PREFIX = "feign-auth.cache.";

	private static final String REDIS_PREFIX = "feign-auth.cache.redis.";

	private static final String SERVICES_PREFIX = "feign-auth.services.";

	private FeignAuthPropertiesValidator() {
	}

	/**
	 * 校验 HTTP、缓存和各服务的鉴权选项，错误消息会指出具体配置键。
	 * @param properties 待校验的配置
	 * @throws FeignAuthConfigurationException 配置值非法
	 */
	static void validate(FeignAuthProperties properties) {
		validateHttp(properties.getHttp());
		validateCacheProvider(properties.getCache());
		if (isRedisProvider(properties.getCache())) {
			validateRedis(properties.getCache().getRedis());
		}
		warnIfTokenRequestExceedsLockBudget(properties.getHttp(), properties.getCache());
		if (properties.getServices() != null) {
			properties.getServices().forEach(FeignAuthPropertiesValidator::validateService);
		}
	}

	/** 校验取号 HTTP 超时和连接池上限，避免非法值在建池或请求时才暴露。 */
	private static void validateHttp(FeignAuthProperties.Http http) {
		HttpTimeouts.requirePositive(HTTP_PREFIX + "connect-timeout", http.getConnectTimeout());
		HttpTimeouts.requirePositive(HTTP_PREFIX + "connection-request-timeout",
				http.getConnectionRequestTimeout());
		HttpTimeouts.requirePositive(HTTP_PREFIX + "socket-timeout", http.getSocketTimeout());
		requirePositive(HTTP_PREFIX + "max-total", http.getMaxTotal());
		requirePositive(HTTP_PREFIX + "default-max-per-route", http.getDefaultMaxPerRoute());
	}

	/**
	 * 校验 Redis 键前缀与锁参数；允许只尝试一次，但锁租期必须为正。
	 *
	 * <p>只在 {@code cache.provider=redis} 时调用：local 模式下 Redis 配置不会被任何 Bean 读取，
	 * 写错也不该拦住启动，否则使用方得为一段未启用的配置维持正确值。
	 */
	private static void validateRedis(FeignAuthProperties.Redis redis) {
		if (redis.resolvedMode() == null) {
			throw invalid(REDIS_PREFIX + "mode", redis.getMode(), "must be either 'lua' or 'commands'");
		}
		if (redis.getKeyPrefix() == null) {
			throw invalid(REDIS_PREFIX + "key-prefix", null, "must not be null");
		}
		int maxRetries = redis.getLockMaxRetries();
		if (maxRetries < 0) {
			throw invalid(REDIS_PREFIX + "lock-max-retries", maxRetries, "must not be negative");
		}
		requirePositive(REDIS_PREFIX + "lock-ttl-seconds", redis.getLockTtlSeconds());
		HttpTimeouts.requirePositive(REDIS_PREFIX + "lock-wait-timeout", redis.getLockWaitTimeout());
	}

	/**
	 * 启动期把「取号最坏耗时」与当前锁的预算对一遍：最坏耗时是三个 HTTP 超时之和
	 * （等连接池 + 建连 + 读响应，三段可以依次耗尽）。
	 *
	 * <p>Redis 锁是一次性租期（{@code SETNX uuid EX lock-ttl-seconds}），取号在锁的保护下同步进行；
	 * 租期短于最坏耗时时锁会在回调中途到期，别的实例能拿到锁并重复取一次号，令牌端点流量翻倍，
	 * 而这正是这把锁要防的事。本地锁没有租期（{@code ReentrantLock} 持有到回调结束），但有固定
	 * 10 秒的等待上限，超时后同键的并发调用会直接失败，防击穿逻辑把「等缓存」变成了「等失败」。
	 *
	 * <p>两种情况都只记 WARN 不拦启动：配置本身仍能工作，拦启动会让升级直接失败。
	 */
	private static void warnIfTokenRequestExceedsLockBudget(FeignAuthProperties.Http http,
			FeignAuthProperties.Cache cache) {
		long connectionRequestMillis = HttpTimeouts.toMillis(HTTP_PREFIX + "connection-request-timeout",
				http.getConnectionRequestTimeout());
		long connectMillis = HttpTimeouts.toMillis(HTTP_PREFIX + "connect-timeout", http.getConnectTimeout());
		long socketMillis = HttpTimeouts.toMillis(HTTP_PREFIX + "socket-timeout", http.getSocketTimeout());
		long worstCaseMillis = connectionRequestMillis + connectMillis + socketMillis;
		if (isRedisProvider(cache)) {
			long leaseSeconds = cache.getRedis().getLockTtlSeconds();
			if (leaseSeconds * 1000L < worstCaseMillis && log.isWarnEnabled()) {
				log.warn("FeignAuth: feign-auth.cache.redis.lock-ttl-seconds={}s ({}ms) is shorter than the worst-case"
					+ " token request time ({}ms = feign-auth.http.connection-request-timeout {}ms"
					+ " + connect-timeout {}ms"
					+ " + socket-timeout {}ms); the Redis lock may expire while the token is being fetched, and"
					+ " another instance may fetch a duplicate token", leaseSeconds, leaseSeconds * 1000L,
					worstCaseMillis, connectionRequestMillis, connectMillis, socketMillis);
			}
			return;
		}
		if (worstCaseMillis > 10_000L && log.isWarnEnabled()) {
			log.warn("FeignAuth: worst-case token request time ({}ms) exceeds the fixed local lock wait"
				+ " (10000ms); concurrent callers on the same cache key will fail while a slow token"
				+ " fetch is in progress; reduce feign-auth.http.* timeouts if the IdP is normally slow",
				worstCaseMillis);
		}
	}

	/** {@code cache.provider} 是否为 redis；与 Bean 装配条件一致，忽略大小写。 */
	private static boolean isRedisProvider(FeignAuthProperties.Cache cache) {
		return cache.resolvedProvider() == CacheProvider.REDIS;
	}

	/**
	 * {@code cache.provider} 只有 local/redis 两个取值：拼错时两组 Bean 的条件都不成立，
	 * 使用方只会看到「没有 RedisConnectionFactory」这条与根因无关的消息，故在此按实际值拦住。
	 * 比较用 {@code equalsIgnoreCase}——{@code @ConditionalOnProperty} 的 havingValue 就是这么匹配的：
	 * 大小写不敏感，但首尾空白不忽略，否则 {@code " redis "} 会绕过这里的校验。
	 */
	private static void validateCacheProvider(FeignAuthProperties.Cache cache) {
		if (cache.resolvedProvider() == null) {
			throw invalid(CACHE_PREFIX + "provider", cache.getProvider(), "must be either 'local' or 'redis'");
		}
	}

	/**
	 * 校验单个服务的令牌时效、过期状态、客户端认证方式、路径前缀及 OAuth2 客户端 ID 的唯一性。
	 */
	private static void validateService(String name, FeignAuthProperties.Service service) {
		if (service == null) {
			return;
		}
		validateServiceName(name);
		validateServiceBaseUrl(name, service);
		validateServiceRetry(name, service.getRetry());
		if (service.getAuth() == null) {
			return;
		}
		FeignAuthProperties.Auth auth = service.getAuth();
		String keyPrefix = serviceKey(name, "auth.");
		if (auth.getExpireAheadSeconds() < 0L) {
			throw invalid(keyPrefix + "expire-ahead-seconds", auth.getExpireAheadSeconds(),
					"must not be negative");
		}
		Long tokenExpiresInSeconds = auth.getTokenExpiresInSeconds();
		if (tokenExpiresInSeconds != null && tokenExpiresInSeconds <= 0L) {
			throw invalid(keyPrefix + "token-expires-in-seconds", tokenExpiresInSeconds,
					"must be greater than 0");
		}
		validateExpiredTokenStatuses(keyPrefix, auth);
		validateClientAuthentication(keyPrefix, auth);
		validatePathPrefixes(keyPrefix + "path-prefixes", auth.getPathPrefixes());
		validateClients(keyPrefix + "clients", auth);
	}

	/** 校验服务级重试策略、退避参数、失败类型、方法和路径白名单。 */
	private static void validateServiceRetry(String name, FeignAuthProperties.Retry retry) {
		String keyPrefix = serviceKey(name, "retry.");
		if (retry == null) {
			throw invalid(serviceKey(name, "retry"), null, "must not be null");
		}
		if (retry.getStrategy() == null) {
			throw invalid(keyPrefix + "strategy", null, "must be DEFAULT or NEVER_RETRY");
		}
		if (retry.getMaxAttempts() < 1) {
			throw invalid(keyPrefix + "max-attempts", retry.getMaxAttempts(),
					"must be greater than or equal to 1");
		}
		HttpTimeouts.requirePositive(keyPrefix + "initial-backoff", retry.getInitialBackoff());
		HttpTimeouts.requirePositive(keyPrefix + "max-backoff", retry.getMaxBackoff());
		long initialBackoffMillis = HttpTimeouts.toMillis(keyPrefix + "initial-backoff", retry.getInitialBackoff());
		long maxBackoffMillis = HttpTimeouts.toMillis(keyPrefix + "max-backoff", retry.getMaxBackoff());
		requirePositive(keyPrefix + "initial-backoff", initialBackoffMillis);
		requirePositive(keyPrefix + "max-backoff", maxBackoffMillis);
		if (initialBackoffMillis > maxBackoffMillis) {
			throw invalid(keyPrefix + "initial-backoff", retry.getInitialBackoff(),
					"must not be greater than max-backoff");
		}
		if (retry.getRetryOn() == null) {
			throw invalid(keyPrefix + "retry-on", null, "must not be null");
		}
		if (retry.getAlwaysRetryMethods() != null) {
			for (String method : retry.getAlwaysRetryMethods()) {
				validateRetryMethod(keyPrefix + "always-retry-methods", method);
			}
		}
		if (retry.getPathPrefixes() != null) {
			for (Map.Entry<String, List<String>> entry : retry.getPathPrefixes().entrySet()) {
				String method = validateRetryMethod(keyPrefix + "path-prefixes", entry.getKey());
				validatePathPrefixes(keyPrefix + "path-prefixes." + method, entry.getValue());
			}
		}
	}

	/** 将配置中的 HTTP 方法名按 Feign 枚举校验，避免拼写错误静默禁用白名单。 */
	private static String validateRetryMethod(String key, String method) {
		Request.HttpMethod parsed = HttpMethods.parseOrNull(method);
		if (parsed == null) {
			throw invalid(key, method, "must contain valid HTTP method names");
		}
		return parsed.name();
	}

	private static void validateClients(String keyPrefix, FeignAuthProperties.Auth auth) {
		List<FeignAuthProperties.Client> clients = auth.getClients();
		if (clients == null) {
			return;
		}
		boolean oauth2 = auth.isOAuth2();
		Map<String, Integer> clientIndexesById = new HashMap<>();
		for (int i = 0; i < clients.size(); i++) {
			FeignAuthProperties.Client client = clients.get(i);
			if (client == null) {
				continue;
			}
			String clientKey = keyPrefix + "[" + i + "]";
			validatePathPrefixes(clientKey + ".path-prefixes", client.getPathPrefixes());
			String id = client.getId();
			if (oauth2 && StringUtils.isNotBlank(id)) {
				Integer firstIndex = clientIndexesById.putIfAbsent(id, i);
				if (firstIndex != null) {
					throw invalid(clientKey + ".id", id,
							"must be unique within the OAuth2 service; already used by "
									+ keyPrefix + "[" + firstIndex + "].id");
				}
			}
		}
	}

	/**
	 * 空白前缀 normalize 后落进 {@code "/"} 兜底分支：一条笔误的空串会让该凭证悄悄匹配所有路径，
	 * 等于扩大了凭证的使用范围，故在启动期点名拦住。null 元素同样落进兜底分支，一并拒绝；
	 * 只有 query、重复斜杠等缺少实际路径段的前缀也会归一化成根路径，同样拒绝。
	 * 显式的 {@code "/"} 仍是文档声明的兜底写法。
	 */
	private static void validatePathPrefixes(String key, List<String> prefixes) {
		if (prefixes == null) {
			return;
		}
		for (String prefix : prefixes) {
			if (prefix == null || StringUtils.isBlank(prefix)) {
				throw invalid(key, prefix, "must not contain blank entries; use '/' to match all paths");
			}
			if (!"/".equals(prefix) && "/".equals(PathUtils.normalizeRequestPath(prefix))) {
				throw invalid(key, prefix, "must contain a path segment; use '/' to match all paths");
			}
		}
	}

	/**
	 * 校验服务名不含冒号；服务名是令牌缓存键与锁键的前缀定界符，含冒号会让不同服务拼出同一个键。
	 * <p>例：{@code feign-auth.services.order.base-url} 中的 {@code order} 为服务名。
	 * @param name 服务名，可为 {@code null}
	 * @throws FeignAuthConfigurationException 服务名含冒号
	 */
	private static void validateServiceName(String name) {
		if (name != null && name.indexOf(':') >= 0) {
			throw invalid(SERVICES_PREFIX + name, name, "must not contain ':'");
		}
	}

	/**
	 * 检查服务的 {@code base-url} 是否能用于匹配。
	 *
	 * <p>匹配请求时比较的是 authority（{@code scheme://host:port}），请求侧必然是带 scheme 和 host 的
	 * http(s) 绝对地址。因此 {@code base-url} 为空、不是绝对地址、或不是 http(s) 的服务，
	 * 永远匹配不到任何请求——它不是「配错了」，而是「配了但没生效」。
	 *
	 * <p>这里在启动期就拦住并点名配置键，理由与 {@code cache.provider} 一致：否则使用方只能在
	 * 「no service config matched」这条与根因无关的消息里看到一串服务名，定位不到是哪个服务没配上。
	 * {@code base-url} 是匹配的前提，缺了它这个服务项没有任何意义。
	 */
	private static void validateServiceBaseUrl(String name, FeignAuthProperties.Service service) {
		String key = serviceKey(name, "base-url");
		String baseUrl = service.getBaseUrl();
		if (StringUtils.isBlank(baseUrl)) {
			throw invalid(key, baseUrl, "must not be blank");
		}
		String authority = PathUtils.parseBaseUrl(baseUrl).getAuthority();
		if (authority == null) {
			throw invalid(key, baseUrl,
					"must be an absolute URL with scheme and host, e.g. https://api.example.com");
		}
		if (!authority.startsWith("http://") && !authority.startsWith("https://")) {
			throw invalid(key, baseUrl, "must use http or https");
		}
	}

	/**
	 * {@code client-authentication} 只有 auto/basic/parameters 三个取值：拼错时取号会静默退回默认行为
	 * （GET 用 Basic、POST 用参数），使用方以为切换了认证方式却没有任何提示，故在启动期点名拦住。
	 */
	private static void validateClientAuthentication(String keyPrefix, FeignAuthProperties.Auth auth) {
		if (auth.resolvedClientAuthentication() == null) {
			throw invalid(keyPrefix + "client-authentication", auth.getClientAuthentication(),
					"must be one of 'auto' (GET uses basic, POST uses parameters), 'basic', 'parameters'");
		}
	}

	/**
	 * {@code expired-token-statuses} 有两个消费位置：HTTP 响应状态码匹配，以及配置了
	 * {@code response-status-field} 时对响应体字段值的匹配——后者允许是 10001 / -1 这类
	 * 业务状态码（见 README「过期令牌的识别」）。因此只在未配置 {@code response-status-field}
	 * 时才按 HTTP 码范围校验：此时列表只会与 HTTP 码比较，范围外的值必然是笔误；
	 * 配置了业务码字段则一律放行，仅禁止 null 元素。
	 */
	private static void validateExpiredTokenStatuses(String keyPrefix, FeignAuthProperties.Auth auth) {
		List<Integer> statuses = auth.getExpiredTokenStatuses();
		if (statuses == null) {
			return;
		}
		boolean businessStatusCodeEnabled = StringUtils.isNotBlank(auth.getResponseStatusField());
		for (Integer status : statuses) {
			if (status == null) {
				throw invalid(keyPrefix + "expired-token-statuses", null, "must not contain null");
			}
			if (!businessStatusCodeEnabled && (status < 100 || status > 599)) {
				throw invalid(keyPrefix + "expired-token-statuses", status,
						"must be an HTTP status code between 100 and 599; business status codes such as"
								+ " 10001 are allowed only together with response-status-field");
			}
		}
	}

	/** 拒绝为零或负数的配置项，并在异常中带上配置键。 */
	private static void requirePositive(String key, long value) {
		if (value <= 0) {
			throw invalid(key, value, "must be greater than 0");
		}
	}

	/** 统一配置异常的文案，保留配置键、收到的值和合法范围。 */
	private static FeignAuthConfigurationException invalid(String key, Object value, String requirement) {
		return new FeignAuthConfigurationException(
				"FeignAuth: invalid configuration " + key + "=" + value + ", " + requirement);
	}

	/** 服务配置键：{@code feign-auth.services.<name>.<suffix>}。 */
	private static String serviceKey(String name, String suffix) {
		return SERVICES_PREFIX + name + "." + suffix;
	}

}
