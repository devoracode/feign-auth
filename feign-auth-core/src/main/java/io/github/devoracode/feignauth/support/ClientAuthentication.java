package io.github.devoracode.feignauth.support;

import org.apache.commons.lang3.StringUtils;

/**
 * OAuth2 客户端凭证的发送方式，对应配置项
 * {@code feign-auth.services.<name>.auth.client-authentication}。
 *
 * @author devoracode
 * @since 2.3.0
 */
public enum ClientAuthentication {

	/** GET 使用 Basic，POST 使用请求参数。 */
	AUTO("auto"),

	/** 始终使用 RFC 6749 的 {@code client_secret_basic}。 */
	BASIC("basic"),

	/** 始终把凭证放进请求参数或表单。 */
	PARAMETERS("parameters");

	private final String value;

	ClientAuthentication(String value) {
		this.value = value;
	}

	/**
	 * 配置中使用的取值。例：{@code ClientAuthentication.BASIC.value()} 返回 {@code "basic"}。
	 * @return 小写取值
	 */
	public String value() {
		return this.value;
	}

	/**
	 * 解析配置值，忽略大小写与首尾空白。
	 * <p>例：{@code ClientAuthentication.from("BASIC")} 返回 {@link #BASIC}。
	 * @param value 配置值，可为 {@code null}
	 * @return 对应的枚举；空白或未知取值时返回 {@code null}
	 */
	public static ClientAuthentication from(String value) {
		if (StringUtils.isBlank(value)) {
			return null;
		}
		String normalized = value.trim();
		for (ClientAuthentication mode : values()) {
			if (mode.value.equalsIgnoreCase(normalized)) {
				return mode;
			}
		}
		return null;
	}

}
