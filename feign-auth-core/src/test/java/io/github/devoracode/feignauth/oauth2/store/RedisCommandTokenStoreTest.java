package io.github.devoracode.feignauth.oauth2.store;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import io.github.devoracode.feignauth.oauth2.OAuth2AccessToken;
import io.github.devoracode.feignauth.oauth2.store.SharedEvictionTokenStore.EvictionResult;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisCommandTokenStoreTest {

	private static final String TOKEN_KEY = "feign-auth:token:svc:client";

	private static final String LOCK_KEY = "feign-auth:lock:svc:client";

	private static final String COOLDOWN_KEY = "feign-auth:eviction-cooldown:svc:client";

	private static final String TOKEN_JSON = "{\"accessToken\":\"t\",\"ttl\":60,\"expireAt\":0}";

	@Test
	@SuppressWarnings("unchecked")
	void putIfOwnerUsesCommandsWithoutLuaScript() {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redisTemplate.opsForValue()).thenReturn(values);
		when(values.get(LOCK_KEY)).thenReturn("owner");
		when(values.setIfAbsent(eq(TOKEN_KEY), anyString(), anyLong(), eq(TimeUnit.SECONDS))).thenReturn(true);
		RedisCommandTokenStore store = new RedisCommandTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.putIfOwner("svc:client", token(), LOCK_KEY, "owner")).isTrue();
		verify(redisTemplate, never()).execute(any(RedisScript.class), any(), any(), any(), any());
	}

	@Test
	void conditionalRemoveUsesCommandsWithoutLuaScript() {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redisTemplate.opsForValue()).thenReturn(values);
		when(values.get(TOKEN_KEY)).thenReturn(TOKEN_JSON, TOKEN_JSON);
		when(redisTemplate.delete(TOKEN_KEY)).thenReturn(true);
		RedisCommandTokenStore store = new RedisCommandTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.remove("svc:client", "t")).isTrue();
		verify(redisTemplate, never()).execute(any(RedisScript.class), any(), anyString());
	}

	@Test
	void evictionUsesCommandsWithoutLuaScript() {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redisTemplate.opsForValue()).thenReturn(values);
		when(redisTemplate.hasKey(COOLDOWN_KEY)).thenReturn(false);
		when(values.get(TOKEN_KEY)).thenReturn(TOKEN_JSON, TOKEN_JSON);
		when(values.setIfAbsent(eq(COOLDOWN_KEY), eq("1"), eq(30_000L), eq(TimeUnit.MILLISECONDS)))
				.thenReturn(true);
		when(redisTemplate.delete(TOKEN_KEY)).thenReturn(true);
		RedisCommandTokenStore store = new RedisCommandTokenStore(redisTemplate, new FeignAuthProperties.Redis());

		assertThat(store.evict("svc:client", "t", 30_000L)).isEqualTo(EvictionResult.EVICTED);
		verify(redisTemplate, never()).execute(any(RedisScript.class), any(), anyString(), anyString());
	}

	private static OAuth2AccessToken token() {
		OAuth2AccessToken token = new OAuth2AccessToken();
		token.setAccessToken("t");
		token.setTtl(60L);
		return token;
	}

}
