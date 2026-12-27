package io.github.grandtheory.moss.adapter.postgres;

/** JDBC/SQL 失败的统一包装；应用层只看到这一个运行时异常。 */
public class PersistenceException extends RuntimeException {

    public PersistenceException(String message) {
        super(message);
    }

    public PersistenceException(String message, Throwable cause) {
        super(message, cause);
    }
}
