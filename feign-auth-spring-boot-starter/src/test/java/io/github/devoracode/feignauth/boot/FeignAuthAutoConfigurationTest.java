package io.github.devoracode.feignauth.boot;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.feign.ServiceMatcher;
import io.github.devoracode.feignauth.header.HeaderManager;
import io.github.devoracode.feignauth.oauth2.OAuth2ClientMatcher;
import io.github.devoracode.feignauth.oauth2.OAuth2TokenRequestClient;
import io.github.devoracode.feignauth.oauth2.TokenFetcher;
import io.github.devoracode.feignauth.oauth2.lock.LockProvider;
import io.github.devoracode.feignauth.oauth2.lock.RedisLockProvider;
import io.github.devoracode.feignauth.oauth2.store.RedisTokenStore;
import io.github.devoracode.feignauth.oauth2.store.TokenStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class FeignAuthAutoConfigurationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withUserConfiguration(FeignAuthAutoConfiguration.class);

	@Test
	void tokenRequestClientIsManagedAndClosedOnShutdown() {
		AtomicReference<OAuth2TokenRequestClient> reference = new AtomicReference<>();
		this.runner.run(context -> {
			assertThat(context).hasSingleBean(OAuth2TokenRequestClient.class);
			reference.set(context.getBean(OAuth2TokenRequestClient.class));
		});

		// 容器关闭后，内部 HttpClient 连接池应已被容器调用 close() 关闭
		assertThatThrownBy(() -> reference.get().requestToken("svc", oauth2Service(), client()))
				.hasStackTraceContaining("shut down");
	}

	@Test
	void fixedInternalBeansUseDedicatedNames() {
		this.runner.run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context.getBeanNamesForType(ServiceMatcher.class)).containsExactly("feignAuthServiceMatcher");
			assertThat(context.getBeanNamesForType(OAuth2ClientMatcher.class))
					.containsExactly("feignAuthOAuth2ClientMatcher");
			assertThat(context.getBeanNamesForType(HeaderManager.class)).containsExactly("feignAuthHeaderManager");
			assertThat(context.getBeanNamesForType(OAuth2TokenRequestClient.class))
					.containsExactly("feignAuthTokenRequestClient");
			assertThat(context.getBeanNamesForType(TokenFetcher.class)).containsExactly("feignAuthTokenFetcher");
		});
	}

	@Test
	void differentNamedTokenRequestClientDoesNotReplaceFixedBean() {
		OAuth2TokenRequestClient custom = mock(OAuth2TokenRequestClient.class);
		this.runner.withBean(OAuth2TokenRequestClient.class, () -> custom).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context.getBeansOfType(OAuth2TokenRequestClient.class)).hasSize(2);
			assertThat(context.getBean(OAuth2TokenRequestClient.class))
					.isSameAs(context.getBean("feignAuthTokenRequestClient"))
					.isNotSameAs(custom);
		});
	}

	@Test
	void differentNamedMatchersAndHeaderManagerDoNotReplaceFixedBeans() {
		ServiceMatcher customServiceMatcher = mock(ServiceMatcher.class);
		OAuth2ClientMatcher customClientMatcher = mock(OAuth2ClientMatcher.class);
		HeaderManager customHeaderManager = mock(HeaderManager.class);
		this.runner.withBean(ServiceMatcher.class, () -> customServiceMatcher)
				.withBean(OAuth2ClientMatcher.class, () -> customClientMatcher)
				.withBean(HeaderManager.class, () -> customHeaderManager)
				.run(context -> {
					assertThat(context).hasNotFailed();
					assertThat(context.getBean(ServiceMatcher.class))
							.isSameAs(context.getBean("feignAuthServiceMatcher"))
							.isNotSameAs(customServiceMatcher);
					assertThat(context.getBean(OAuth2ClientMatcher.class))
							.isSameAs(context.getBean("feignAuthOAuth2ClientMatcher"))
							.isNotSameAs(customClientMatcher);
					assertThat(context.getBean(HeaderManager.class))
							.isSameAs(context.getBean("feignAuthHeaderManager"))
							.isNotSameAs(customHeaderManager);
				});
	}

	@Test
	void starterDoesNotPublishObjectMapperBean() {
		// starter 不向应用上下文注册任何 ObjectMapper：内部一律用 support/JsonUtils 的固定映射器。
		// 使用方 getBean(ObjectMapper.class) 只会拿到自己的（或报缺失），语义清晰
		this.runner.run(context -> assertThat(context).doesNotHaveBean(ObjectMapper.class));
	}

	@Test
	void applicationObjectMapperDoesNotConflictWithStarter() {
		ObjectMapper custom = new ObjectMapper();
		this.runner.withBean(ObjectMapper.class, () -> custom).run(context -> {
			assertThat(context).hasSingleBean(ObjectMapper.class);
			assertThat(context.getBean(ObjectMapper.class)).isSameAs(custom);
			// starter 不消费它，取号客户端照常装配
			assertThat(context).hasSingleBean(OAuth2TokenRequestClient.class);
		});
	}

	@Test
	void httpPropertiesBindFromConfiguration() {
		this.runner.withPropertyValues("feign-auth.http.connect-timeout=2s", "feign-auth.http.max-total=5",
				"feign-auth.http.default-max-per-route=3")
				.run(context -> {
					FeignAuthProperties.Http http = context.getBean(FeignAuthProperties.class).getHttp();
					assertThat(http.getConnectTimeout()).isEqualTo(java.time.Duration.ofSeconds(2));
					assertThat(http.getMaxTotal()).isEqualTo(5);
					assertThat(http.getDefaultMaxPerRoute()).isEqualTo(3);
				});
	}

	@Test
	void redisProviderWorksViaConnectionFactoryWithoutAnyUserTemplates() {
		this.runner.withPropertyValues("feign-auth.cache.provider=redis")
				.withBean(RedisConnectionFactory.class, () -> mock(RedisConnectionFactory.class))
				.run(context -> {
					assertThat(context.getBean(TokenStore.class)).isExactlyInstanceOf(RedisTokenStore.class);
					assertThat(context.getBean(LockProvider.class)).isExactlyInstanceOf(RedisLockProvider.class);
					assertThat(context).hasSingleBean(TokenFetcher.class);
				});
	}

	@Test
	void invalidRedisModeFailsStartupNamingTheKey() {
		this.runner.withPropertyValues("feign-auth.cache.provider=redis", "feign-auth.cache.redis.mode=unknown")
				.withBean(RedisConnectionFactory.class, () -> mock(RedisConnectionFactory.class))
				.run(context -> {
					assertThat(context).hasFailed();
					assertThat(context.getStartupFailure())
							.hasRootCauseInstanceOf(FeignAuthConfigurationException.class)
							.hasStackTraceContaining("feign-auth.cache.redis.mode=unknown");
				});
	}

	@Test
	void cacheProviderWithSurroundingWhitespaceFailsStartupNamingTheKey() {
		// @ConditionalOnProperty 按原始值比较、不会 trim：带空白的值让两组存储 Bean 都不注册。
		// 启动校验必须同口径拒绝，否则报错会被推迟到后续装配，指向与根因无关的方向
		this.runner.withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(
				new MapPropertySource("cacheProviderWithWhitespace",
						Collections.singletonMap("feign-auth.cache.provider", " redis "))))
				.run(context -> {
			assertThat(context).hasFailed();
			assertThat(context.getStartupFailure())
					.hasRootCauseInstanceOf(FeignAuthConfigurationException.class)
					.hasStackTraceContaining("feign-auth.cache.provider= redis ")
					.hasStackTraceContaining("must be either 'local' or 'redis'");
		});
	}

	@Test
	void invalidHttpPropertyFailsStartupNamingTheKey() {
		this.runner.withPropertyValues("feign-auth.http.socket-timeout=0s").run(context -> {
			assertThat(context).hasFailed();
			assertThat(context.getStartupFailure()).hasStackTraceContaining("feign-auth.http.socket-timeout");
		});
	}

	@Test
	void duplicateOAuth2ClientIdFailsStartupEvenForDifferentRoutes() {
		this.runner.withPropertyValues(
				"feign-auth.services.orders.base-url=https://orders.example.com",
				"feign-auth.services.orders.auth.type=oauth2",
				"feign-auth.services.orders.auth.clients[0].id=shared-client",
				"feign-auth.services.orders.auth.clients[0].path-prefixes[0]=/orders",
				"feign-auth.services.orders.auth.clients[1].id=shared-client",
				"feign-auth.services.orders.auth.clients[1].path-prefixes[0]=/reports")
				.run(context -> {
					assertThat(context).hasFailed();
					assertThat(context.getStartupFailure())
							.hasRootCauseInstanceOf(FeignAuthConfigurationException.class)
							.hasStackTraceContaining("feign-auth.services.orders.auth.clients[1].id=shared-client")
							.hasStackTraceContaining("already used by feign-auth.services.orders.auth.clients[0].id");
				});
	}

	@Test
	void distinctOAuth2ServicesCanUseTheSameClientId() {
		this.runner.withPropertyValues(
				"feign-auth.services.orders.base-url=https://orders.example.com",
				"feign-auth.services.orders.auth.type=oauth2",
				"feign-auth.services.orders.auth.clients[0].id=shared-client",
				"feign-auth.services.reports.base-url=https://reports.example.com",
				"feign-auth.services.reports.auth.type=oauth2",
				"feign-auth.services.reports.auth.clients[0].id=shared-client")
				.run(context -> assertThat(context).hasNotFailed());
	}

	@Test
	void redisProviderWithoutConnectionFactoryNamesTheRootCause() {
		// provider=redis 却没有 RedisConnectionFactory 时，两个 redis Bean 的条件都不成立，
		// 使用方只能看到「TokenStore 注入不上」这条与根因无关的 NoSuchBeanDefinitionException
		this.runner.withPropertyValues("feign-auth.cache.provider=redis").run(context -> {
			assertThat(context).hasFailed();
			assertThat(context.getStartupFailure()).hasStackTraceContaining("feign-auth.cache.provider=redis")
					.hasStackTraceContaining("RedisConnectionFactory")
					.hasStackTraceContaining(FeignAuthConfigurationException.class.getName());
		});
	}

	@Test
	void redisProviderKeepsUserDefinedTokenStoreWhenNoConnectionFactoryExists() {
		// 使用方自备 TokenStore + LockProvider 时不该被快速失败拦截，哪怕容器里没有 Redis 连接
		this.runner.withPropertyValues("feign-auth.cache.provider=redis")
				.withBean(io.github.devoracode.feignauth.oauth2.store.TokenStore.class,
						io.github.devoracode.feignauth.oauth2.store.LocalTokenStore::new)
				.withBean(io.github.devoracode.feignauth.oauth2.lock.LockProvider.class,
						() -> new io.github.devoracode.feignauth.oauth2.lock.LocalLockProvider(
								Duration.ofSeconds(10)))
				.run(context -> assertThat(context).hasNotFailed());
	}

	@Test
	void userDefinedTokenFetcherDoesNotSuppressRedisValidation() {
		this.runner.withPropertyValues("feign-auth.cache.provider=redis")
				.withBean(TokenFetcher.class, () -> mock(TokenFetcher.class))
				.run(context -> {
					assertThat(context).hasFailed();
					assertThat(context.getStartupFailure())
							.hasStackTraceContaining("feign-auth.cache.provider=redis")
							.hasStackTraceContaining("RedisConnectionFactory")
							.hasStackTraceContaining(FeignAuthConfigurationException.class.getName());
				});
	}

	@Test
	void differentNamedTokenFetcherDoesNotReplaceFixedBean() {
		TokenFetcher custom = mock(TokenFetcher.class);
		this.runner.withBean(TokenFetcher.class, () -> custom).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context.getBeansOfType(TokenFetcher.class)).hasSize(2);
			assertThat(context.getBean(TokenFetcher.class))
					.isSameAs(context.getBean("feignAuthTokenFetcher"))
					.isNotSameAs(custom);
		});
	}

	private static FeignAuthProperties.Service oauth2Service() {
		FeignAuthProperties.Service service = new FeignAuthProperties.Service();
		service.setBaseUrl("http://127.0.0.1");
		FeignAuthProperties.Auth auth = new FeignAuthProperties.Auth();
		auth.setType("oauth2");
		auth.setTokenUrl("http://127.0.0.1:1/token");
		service.setAuth(auth);
		return service;
	}

	private static FeignAuthProperties.Client client() {
		FeignAuthProperties.Client client = new FeignAuthProperties.Client();
		client.setId("id");
		client.setSecret("secret");
		return client;
	}

}
