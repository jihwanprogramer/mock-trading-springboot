package com.example.mockstalk.common.custom_annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Redisson distributed lock around a method.
 * <p>
 * {@link #key()} is a SpEL expression evaluated against method parameters
 * (e.g. {@code "'account:' + #accountId"}).
 * </p>
 * <p>
 * {@link #leaseTime()} {@code < 0} enables Redisson's lock watchdog
 * ({@code RLock.tryLock(waitTime, unit)} — lease auto-extends while the holder is alive).
 * A positive leaseTime uses fixed TTL {@code tryLock(wait, lease, unit)}.
 * </p>
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface DistributedLock {

	/** SpEL expression for the lock key (method args bound as {@code #paramName}). */
	String key();

	/** Max time to wait for lock acquisition (seconds). */
	long waitTime() default 5;

	/**
	 * Lock lease in seconds. Use {@code -1} (default) for watchdog auto-renewal.
	 * Positive values set a fixed lease (risk: expires before TX finishes).
	 */
	long leaseTime() default -1;
}
