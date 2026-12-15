package io.github.devoracode.feignauth.oauth2.lock;

import io.github.devoracode.feignauth.exception.FeignAuthConfigurationException;
import io.github.devoracode.feignauth.exception.FeignAuthTokenException;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 使用按 key 创建的公平锁协调同一进程内的并发刷新。
 *
 * <p>每个 key 独占一把锁，不同 key 之间不存在分段冲突；锁对象随引用计数归零回收，
 * 因此映射表的大小只与同时在用的 key 数量有关。等待中的线程也计入引用，
 * 持锁线程释放后条目不会在仍有线程排队时被换掉。
 * <p>等待上限由构造器传入；Starter 按取号 HTTP 超时自动计算，默认配置下为 21 秒。
 */
@Slf4j
public class LocalLockProvider implements LockProvider {

	/** {@code null} 键的占位符：{@link ConcurrentHashMap} 不接受 null 键。 */
	private static final Object NULL_KEY = new Object();

	private final ConcurrentHashMap<Object, LockRef> locks = new ConcurrentHashMap<>();

	private final long lockWaitTimeoutMillis;

	private final long holdWarnMillis;

	/**
	 * 使用指定等待上限创建本地锁；持锁告警阈值与等待上限相同。
	 * <p>例：{@code new LocalLockProvider(Duration.ofSeconds(21))}。
	 * @param lockWaitTimeout 获取锁的最长等待时间，必须为正
	 */
	public LocalLockProvider(Duration lockWaitTimeout) {
		long waitMillis = positiveMillis(lockWaitTimeout);
		this.lockWaitTimeoutMillis = waitMillis;
		this.holdWarnMillis = waitMillis;
	}

	/**
	 * {@inheritDoc}
	 * <p>等待上限由构造器决定，超时后不再阻塞业务线程；持锁超过上限记一条 WARN。
	 * @throws FeignAuthTokenException 等待超时、等待中断，或回调抛出未分类的异常
	 */
	@Override
	public <T> T execute(String key, Callable<T> callable) {
		Object lockKey = key == null ? NULL_KEY : key;
		LockRef ref = retain(lockKey);
		boolean locked = false;
		try {
			locked = ref.lock.tryLock(this.lockWaitTimeoutMillis, TimeUnit.MILLISECONDS);
			if (!locked) {
				throw new FeignAuthTokenException("Failed to acquire lock for key: " + key);
			}
			long startedAtNanos = System.nanoTime();
			try {
				return callable.call();
			}
			catch (FeignAuthConfigurationException | FeignAuthTokenException ex) {
				throw ex;
			}
			catch (Exception e) {
				throw new FeignAuthTokenException("Error executing with lock for key: " + key, e);
			}
			finally {
				warnIfHeldTooLong(key, startedAtNanos);
			}
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new FeignAuthTokenException("Lock acquisition interrupted for key: " + key, e);
		}
		finally {
			// 必须先解锁再减计数：反过来的话条目可能在仍持锁时被移除，
			// 后来的线程会拿到一把新锁，同一 key 上出现两个执行者。
			// unlock 放在内层 try，保证它抛异常时引用计数仍会释放，条目不会永久泄漏
			try {
				if (locked) {
					ref.lock.unlock();
				}
			}
			finally {
				release(lockKey);
			}
		}
	}

	/** 取出或创建键对应的锁并增加引用计数；计数含等待中的线程，故持锁期间条目不会被移除。 */
	private LockRef retain(Object key) {
		return this.locks.compute(key, (ignored, existing) -> {
			LockRef ref = existing == null ? new LockRef() : existing;
			ref.references++;
			return ref;
		});
	}

	/** 引用计数归零才移除条目，避免在仍有线程排队时换用一把新锁。 */
	private void release(Object key) {
		this.locks.computeIfPresent(key, (ignored, ref) -> --ref.references == 0 ? null : ref);
	}

	/** 持锁超过等待上限时记录 WARN：同一 key 的后续调用此刻已经等不到锁。 */
	private void warnIfHeldTooLong(String key, long startedAtNanos) {
		long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
		if (elapsedMillis > this.holdWarnMillis && log.isWarnEnabled()) {
			log.warn("FeignAuth [local-lock] callable exceeded lock hold limit for key: {}, elapsed={}ms,"
					+ " limit={}ms; callers waiting on the same key will time out", key, elapsedMillis,
					this.holdWarnMillis);
		}
	}

	private static long positiveMillis(Duration lockWaitTimeout) {
		if (lockWaitTimeout == null) {
			throw new IllegalArgumentException("lockWaitTimeout must not be null");
		}
		long millis = lockWaitTimeout.toMillis();
		if (millis <= 0L) {
			throw new IllegalArgumentException("lockWaitTimeout must be positive");
		}
		return millis;
	}

	/** 当前仍在使用的锁条目数。包内可见，供单元测试校验条目回收。 */
	int trackedKeyCount() {
		return this.locks.size();
	}

	/** 指定键当前的引用计数（持锁与等待中的线程）。包内可见，供单元测试校验条目不会被提前移除。 */
	int trackedReferences(String key) {
		LockRef ref = this.locks.get(key == null ? NULL_KEY : key);
		return ref == null ? 0 : ref.references;
	}

	/** 单个键的公平锁与引用计数；计数只在 {@link #locks} 的 compute 中读写。 */
	private static final class LockRef {

		private final ReentrantLock lock = new ReentrantLock(true);

		private int references;

	}

}
