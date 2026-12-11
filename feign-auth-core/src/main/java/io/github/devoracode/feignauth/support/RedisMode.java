package io.github.devoracode.feignauth.support;

import org.apache.commons.lang3.StringUtils;

/**
 * 内置 Redis 缓存与锁的实现方式，对应配置项 {@code feign-auth.cache.redis.mode}。
 *
 * @author devoracode
 * @since 2.3.0
 */
public enum RedisMode {

	/** 使用 Lua 脚本原子执行缓存与锁操作。 */
	LUA("lua"),

	/** 使用普通 Redis 命令组合实现。 */
	COMMANDS("commands");

	private final String value;

	RedisMode(String value) {
		this.value = value;
	}

	/**
	 * 配置中使用的取值。例：{@code RedisMode.COMMANDS.value()} 返回 {@code "commands"}。
	 * @return 小写取值
	 */
	public String value() {
		return this.value;
	}

	/**
	 * 解析配置值，忽略大小写与首尾空白。
	 * <p>例：{@code RedisMode.from("Commands")} 返回 {@link #COMMANDS}。
	 * @param value 配置值，可为 {@code null}
	 * @return 对应的枚举；空白或未知取值时返回 {@code null}
	 */
	public static RedisMode from(String value) {
		if (StringUtils.isBlank(value)) {
			return null;
		}
		String normalized = value.trim();
		for (RedisMode mode : values()) {
			if (mode.value.equalsIgnoreCase(normalized)) {
				return mode;
			}
		}
		return null;
	}

}
