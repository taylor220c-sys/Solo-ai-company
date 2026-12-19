package local.agent.model.api;

public final class ModelException extends RuntimeException {
    private final int code;

    public ModelException(int code) {
        super(switch (code) {
            case 1000 -> "请检查输入的内容";
            case 1002 -> "请重新登录";
            case 1004 -> "无权执行此操作";
            case 1005 -> "请先修改临时密码";
            case 2000 -> "请检查模型配置和获准的服务地址";
            case 2001 -> "连接或模型不存在";
            case 2002 -> "连接或模型已存在";
            case 2003 -> "配置已变更，请刷新后重试";
            case 2004 -> "连接或模型已停用";
            case 2005 -> "模型并发已满，请稍后重试";
            case 2006 -> "供应商临时限流";
            case 2007 -> "主密钥不可用，请联系部署者";
            case 2008 -> "供应商认证或权限检查失败";
            case 2009 -> "供应商配额不足";
            case 2010 -> "模型、参数或响应无效";
            case 2011 -> "供应商服务暂不可用";
            case 2012 -> "调用超时，远端可能已处理，请勿直接重发";
            case 2013 -> "连接已中断，远端结果未知，请勿直接重发";
            default -> throw new IllegalArgumentException("Unknown model error code");
        });
        this.code = code;
    }

    public int code() { return code; }

    public int status() {
        return switch (code) {
            case 1000, 2000 -> 400;
            case 1002 -> 401;
            case 1004, 1005 -> 403;
            case 2001 -> 404;
            case 2002, 2003, 2004 -> 409;
            case 2005, 2006 -> 429;
            case 2007 -> 503;
            case 2012 -> 504;
            default -> 502;
        };
    }
}
