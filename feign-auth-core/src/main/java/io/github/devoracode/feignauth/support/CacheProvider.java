package io.github.devoracode.feignauth.support;

/**
 * 缓存与锁的实现类型，对应配置项 {@code feign-auth.cache.provider}。
 *
 * <p>配置绑定仍使用字符串以保持属性 API 兼容；比较与分支统一通过本枚举完成，避免散落的
 * {@code "local"} / {@code "redis"} 字面量。
 *
 * @author devoracode
 * @since 2.3.0
 */
public enum CacheProvider {

	/** 进程内缓存与锁。 */
	LOCAL("local"),

	/** Redis 缓存与分布式锁。 */
	REDIS("redis");

	private final String value;

	CacheProvider(String value) {
		this.value = value;
	}

	/**
	 * 配置中使用的取值。例：{@code CacheProvider.REDIS.value()} 返回 {@code "redis"}。
	 * @return 小写取值
	 */
	public String value() {
		return this.value;
	}

	/**
	 * 解析配置值：忽略大小写，但<b>不</b>忽略首尾空白。
	 *
	 * <p>与 {@code @ConditionalOnProperty} 的 {@code havingValue} 同口径。若在此 {@code trim}，
	 * {@code " redis "} 会通过启动校验，却命中不了任何一组存储 Bean，错误被推迟到后续装配阶段。
	 * <p>例：{@code CacheProvider.from("REDIS")} 返回 {@link #REDIS}。
	 * @param value 配置值，可为 {@code null}
	 * @return 对应的枚举；空白、带首尾空白或未知取值时返回 {@code null}
	 */
	public static CacheProvider from(String value) {
		if (value == null) {
			return null;
		}
		for (CacheProvider provider : values()) {
			if (provider.value.equalsIgnoreCase(value)) {
				return provider;
			}
		}
		return null;
	}

}
