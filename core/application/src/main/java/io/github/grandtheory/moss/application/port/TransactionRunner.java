package io.github.grandtheory.moss.application.port;

import java.util.function.Supplier;

/**
 * 把一段应用层工作放进同一个事务。
 *
 * <p>内存实现直接执行；PG 实现绑定连接、提交或回滚。嵌套调用由实现决定是否支持，
 * 当前应用层只包一层。
 */
@FunctionalInterface
public interface TransactionRunner {

    <T> T run(Supplier<T> work);
}
