package io.github.devoracode.feignauth.oauth2.lock;

import io.github.devoracode.feignauth.autoconfigure.FeignAuthProperties;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisCommandLockProviderTest {

	private static final String LOCK_KEY = "feign-auth:lock:svc:client";

	@Test
	@SuppressWarnings("unchecked")
	void unlockUsesCommandsWithoutLuaScript() {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redisTemplate.opsForValue()).thenReturn(values);
		when(values.get(LOCK_KEY)).thenReturn("owner");
		RedisCommandLockProvider provider = new RedisCommandLockProvider(redisTemplate, new FeignAuthProperties.Redis());

		provider.unlock(LOCK_KEY, "owner");

		verify(redisTemplate).delete(LOCK_KEY);
		verify(redisTemplate, never()).execute(any(RedisScript.class), any(), anyString());
	}

	@Test
	@SuppressWarnings("unchecked")
	void unlockDoesNotDeleteAnotherOwnersLock() {
		StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redisTemplate.opsForValue()).thenReturn(values);
		when(values.get(LOCK_KEY)).thenReturn("other-owner");
		RedisCommandLockProvider provider = new RedisCommandLockProvider(redisTemplate, new FeignAuthProperties.Redis());

		provider.unlock(LOCK_KEY, "owner");

		verify(redisTemplate, never()).delete(LOCK_KEY);
		verify(redisTemplate, never()).execute(any(RedisScript.class), any(), anyString());
	}

}
