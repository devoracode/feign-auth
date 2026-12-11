package io.github.devoracode.feignauth.support;

import feign.Request;
import org.apache.commons.lang3.StringUtils;

import java.util.Locale;

/**
 * HTTP 方法名解析工具，统一配置校验与重试策略对 Feign {@link Request.HttpMethod} 的解析口径。
 *
 * <p>配置里的方法名允许大小写和首尾空白；空白或未知名称返回 {@code null}，由调用方决定
 * 是拒绝启动还是静默忽略。
 *
 * @author devoracode
 * @since 2.3.0
 */
public final class HttpMethods {

	private HttpMethods() {
	}

	/**
	 * 解析 HTTP 方法名。
	 *
	 * <p><b>示例：</b></p>
	 * <pre>{@code
	 * HttpMethods.parseOrNull(" get ")   // Request.HttpMethod.GET
	 * HttpMethods.parseOrNull("POST")    // Request.HttpMethod.POST
	 * HttpMethods.parseOrNull("FETCH")   // null
	 * HttpMethods.parseOrNull(" ")       // null
	 * }</pre>
	 *
	 * @param method 配置中的方法名
	 * @return 解析出的方法；空白或未知名称时返回 {@code null}
	 */
	public static Request.HttpMethod parseOrNull(String method) {
		if (StringUtils.isBlank(method)) {
			return null;
		}
		try {
			return Request.HttpMethod.valueOf(method.trim().toUpperCase(Locale.ROOT));
		}
		catch (IllegalArgumentException ex) {
			return null;
		}
	}

}
