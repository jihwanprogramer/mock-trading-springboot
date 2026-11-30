package com.example.mockstalk.common.aop;

import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.mockstalk.common.custom_annotation.DistributedLock;

import lombok.RequiredArgsConstructor;

/**
 * Acquires a Redisson lock, runs the join point inside a transaction, then unlocks.
 * Order: tryLock → TX (commit/rollback) → unlock in finally (including on exceptions).
 */
@Aspect
@Component
@RequiredArgsConstructor
public class DistributedLockAspect {

	private final RedissonClient redissonClient;
	private final PlatformTransactionManager transactionManager;

	private final ExpressionParser parser = new SpelExpressionParser();
	private final ParameterNameDiscoverer parameterNameDiscoverer = new DefaultParameterNameDiscoverer();

	@Around("@annotation(distributedLock)")
	public Object lock(ProceedingJoinPoint joinPoint, DistributedLock distributedLock) throws Throwable {
		String key = evaluateKey(joinPoint, distributedLock.key());
		long waitTime = distributedLock.waitTime();
		long leaseTime = distributedLock.leaseTime();

		RLock lock = redissonClient.getLock(key);

		boolean isLocked = false;
		try {
			if (leaseTime < 0) {
				// Watchdog: Redisson renews the lock while this thread holds it.
				isLocked = lock.tryLock(waitTime, TimeUnit.SECONDS);
			} else {
				isLocked = lock.tryLock(waitTime, leaseTime, TimeUnit.SECONDS);
			}
			if (!isLocked) {
				throw new IllegalStateException("락 획득 실패: key = " + key);
			}

			TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
			transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

			return transactionTemplate.execute(status -> {
				try {
					return joinPoint.proceed();
				} catch (RuntimeException | Error e) {
					status.setRollbackOnly();
					throw e;
				} catch (Throwable throwable) {
					status.setRollbackOnly();
					throw new RuntimeException(throwable);
				}
			});
		} finally {
			if (isLocked && lock.isHeldByCurrentThread()) {
				lock.unlock();
			}
		}
	}

	private String evaluateKey(ProceedingJoinPoint joinPoint, String spel) {
		MethodSignature signature = (MethodSignature)joinPoint.getSignature();
		Method method = signature.getMethod();
		Object[] args = joinPoint.getArgs();

		EvaluationContext context = new StandardEvaluationContext();
		String[] paramNames = parameterNameDiscoverer.getParameterNames(method);
		if (paramNames != null) {
			for (int i = 0; i < paramNames.length; i++) {
				context.setVariable(paramNames[i], args[i]);
			}
		}
		// Also bind by index for -parameters / missing debug names
		for (int i = 0; i < args.length; i++) {
			context.setVariable("p" + i, args[i]);
			context.setVariable("a" + i, args[i]);
		}

		Expression expression = parser.parseExpression(spel);
		String key = expression.getValue(context, String.class);
		if (key == null || key.isBlank()) {
			throw new IllegalStateException("DistributedLock SpEL resolved to empty key: " + spel);
		}
		return key;
	}

}
