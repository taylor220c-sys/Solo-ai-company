package local.agent.platform.service;

public final class AccountException extends RuntimeException {
    private final int code;

    public AccountException(int code) {
        super(switch (code) {
            case 1000 -> "请检查输入的内容";
            case 1001 -> "当前密码不正确";
            case 1002 -> "请重新登录";
            case 1003 -> "账号或密码不可用";
            case 1004 -> "无权执行此操作";
            case 1005 -> "请先修改临时密码";
            case 1006 -> "请求令牌已失效，请重试";
            case 1007 -> "账号不存在";
            case 1008 -> "账号已存在";
            case 1009 -> "账号已变更，请刷新后重试";
            case 1010 -> "请先退出当前账号";
            case 1011 -> "请求过于频繁，请稍后重试";
            case 1099 -> "服务暂时不可用";
            default -> throw new IllegalArgumentException("Unknown error code");
        });
        this.code = code;
    }

    public int code() { return code; }

    public int status() {
        return switch (code) {
            case 1000, 1001 -> 400;
            case 1002, 1003 -> 401;
            case 1004, 1005, 1006 -> 403;
            case 1007 -> 404;
            case 1008, 1009, 1010 -> 409;
            case 1011 -> 429;
            default -> 500;
        };
    }
}
