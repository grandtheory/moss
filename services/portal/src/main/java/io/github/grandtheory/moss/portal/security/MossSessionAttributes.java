package io.github.grandtheory.moss.portal.security;

/** Moss 会话里与页面/审计相关的属性名。 */
public final class MossSessionAttributes {

    public static final String PRINCIPAL_ID = "moss.principalId";
    public static final String SUBJECT = "moss.subject";
    public static final String NAME = "moss.name";
    public static final String LOGIN_AT = "moss.loginAt";

    /** 登录成功后回到 / 还是显式打开的 /portal；只允许这两个值。 */
    public static final String LOGIN_TARGET = "moss.loginTarget";
    /** 通知点击进入 /portal/open?session=... 时，登录成功后要打开的目标会话。 */
    public static final String OPEN_SESSION_AFTER_LOGIN = "moss.openSessionAfterLogin";
    /** 本次授权是否先尝试 prompt=none。 */
    public static final String SILENT_LOGIN = "moss.silentLogin";
    /** 静默探测已因 login_required 回退过一次，普通登录成功后落 /portal。 */
    public static final String SILENT_ATTEMPTED = "moss.silentAttempted";

    private MossSessionAttributes() {
    }
}
