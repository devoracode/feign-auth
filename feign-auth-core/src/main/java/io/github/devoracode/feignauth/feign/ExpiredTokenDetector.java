package io.github.devoracode.feignauth.feign;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.support.AuthType;
import io.github.devoracode.feignauth.support.JsonUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.nio.charset.StandardCharsets;

/**
 * 判断一次 HTTP 错误响应是否表示 OAuth2 令牌过期：先看 HTTP 状态码，再按配置读取响应体中的业务状态字段。
 *
 * @author devoracode
 * @since 2.3.0
 */
@Slf4j
final class ExpiredTokenDetector {

	private ExpiredTokenDetector() {
	}

	/**
	 * 仅当 HTTP 状态未命中且 OAuth2 服务显式配置业务状态路径时，才需要为过期检测读取正文。
	 * @param auth 匹配服务的鉴权配置，可为 {@code null}
	 * @param authType 鉴权类型，可为 {@code null}
	 * @param status HTTP 状态码
	 * @return 是否需要读取正文
	 */
	static boolean needsBody(FeignAuthProperties.Auth auth, AuthType authType, int status) {
		if (auth == null) {
			return false;
		}
		// 仅在以下条件同时满足时才检查响应体：
		// 1. HTTP 状态码本身不是 token 过期状态
		// 2. 该服务为 OAuth2 服务
		// 3. 已显式配置 responseStatusField
		return !auth.isExpiredTokenStatus(status) && authType == AuthType.OAUTH2
				&& StringUtils.isNotBlank(auth.getResponseStatusField());
	}

	/**
	 * 优先匹配 HTTP 状态，再检查完整正文的业务状态；均未命中时返回 {@code null}。
	 * @param auth 匹配服务的鉴权配置，可为 {@code null}
	 * @param status HTTP 状态码
	 * @param bodyBytes 完整响应正文，可为 {@code null}
	 * @return 命中的过期状态；未命中时返回 {@code null}
	 */
	static Integer detect(FeignAuthProperties.Auth auth, int status, byte[] bodyBytes) {
		// 首先检查 HTTP 状态码
		if (auth != null && auth.isExpiredTokenStatus(status)) {
			return status;
		}

		// 若响应体可用，再检查响应体中的状态
		if (bodyBytes == null || bodyBytes.length == 0 || auth == null) {
			return null;
		}

		String responseStatusField = auth.getResponseStatusField();
		if (StringUtils.isBlank(responseStatusField)) {
			return null;
		}

		try {
			String body = new String(bodyBytes, StandardCharsets.UTF_8);
			Integer responseStatus = parseJsonField(body, responseStatusField);
			if (responseStatus != null && auth.isExpiredTokenStatus(responseStatus)) {
				if (log.isDebugEnabled()) {
					log.debug("FeignAuth: detected expired token status {} in response body", responseStatus);
				}
				return responseStatus;
			}
		}
		catch (Exception ex) {
			if (log.isDebugEnabled()) {
				log.debug("Failed to parse response body for expired token check", ex);
			}
		}

		return null;
	}

	/** 沿点分隔的字段路径读取整数或可解析的整数字符串，字段缺失或解析失败时返回 {@code null}。 */
	private static Integer parseJsonField(String jsonBody, String fieldPath) {
		if (StringUtils.isBlank(jsonBody) || StringUtils.isBlank(fieldPath)) {
			return null;
		}

		try {
			JsonNode current = JsonUtils.findPath(jsonBody, fieldPath);
			if (current != null && !current.isNull()) {
				if (current.isIntegralNumber() && current.canConvertToInt()) {
					return current.intValue();
				}
				else if (current.isTextual()) {
					return Integer.parseInt(current.asText());
				}
			}
		}
		catch (Exception ex) {
			if (log.isDebugEnabled()) {
				log.debug("Failed to parse JSON field: {}", fieldPath, ex);
			}
		}

		return null;
	}

}
