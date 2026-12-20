package local.agent.agent.api;

public final class AgentException extends RuntimeException {
    private final int code;

    public AgentException(int code) {
        super(switch (code) {
            case 1000 -> "请检查分页参数";
            case 1002 -> "请重新登录";
            case 1004 -> "无权执行此操作";
            case 1005 -> "请先修改临时密码";
            case 1099 -> "服务暂时不可用";
            case 3000 -> "请检查 Agent 配置";
            case 3001 -> "Agent 不存在";
            case 3002 -> "Agent 名称已存在";
            case 3003 -> "配置已变更，请刷新后重试";
            case 3004 -> "Agent 或聊天模型不可用";
            case 3005 -> "模型或系统提示词已改变，请新建会话";
            case 3006 -> "供应商临时限流";
            case 3007 -> "模型凭据不可用，请联系部署者";
            case 3008 -> "供应商认证或权限检查失败";
            case 3009 -> "供应商配额不足";
            case 3010 -> "模型输入或响应无效";
            case 3011 -> "供应商服务暂不可用";
            case 3012 -> "连接已中断，远端结果未知，请勿直接重发";
            case 4004 -> "并发已满，请稍后重试";
            case 4005 -> "生成超时，请先核对记录";
            case 4008 -> "请求体过大";
            default -> throw new IllegalArgumentException("Unknown agent error code");
        });
        this.code = code;
    }

    public int code() { return code; }

    public int status() {
        return switch (code) {
            case 1000, 3000 -> 400;
            case 1002 -> 401;
            case 1004, 1005 -> 403;
            case 3001 -> 404;
            case 3002, 3003, 3004, 3005 -> 409;
            case 4008 -> 413;
            case 3006, 4004 -> 429;
            case 1099 -> 500;
            case 3007 -> 503;
            case 4005 -> 504;
            default -> 502;
        };
    }
}
