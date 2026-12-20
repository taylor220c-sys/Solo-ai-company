package local.agent.knowledge.api;

public final class KnowledgeException extends RuntimeException {
    private final int code;
    private final int status;

    public KnowledgeException(int code) {
        this(code, switch (code) {
            case 1002 -> "请重新登录";
            case 1004 -> "无权执行此操作";
            case 1005 -> "请先修改临时密码";
            case 1099 -> "服务暂时不可用";
            case 7000 -> "请检查知识库参数";
            case 7001 -> "请检查文件名、UTF-8 文本和切分数量";
            case 7002 -> "上传内容过大";
            case 7003 -> "知识库或文档不存在";
            case 7004 -> "知识库名称已存在";
            case 7005 -> "知识库已变更，请刷新或重新绑定";
            case 7006 -> "该知识库有任务正在进行";
            case 7007 -> "知识库或向量模型不可用";
            case 7008 -> "未找到可用资料";
            case 7009 -> "导入任务已满，请稍后重试";
            case 7010 -> "原件读写失败";
            case 7011 -> "向量或维度异常";
            case 7012 -> "知识库操作超时";
            case 7013 -> "服务重启，任务已中断";
            case 7014 -> "提交人授权已失效";
            default -> throw new IllegalArgumentException("Unknown knowledge error");
        }, switch (code) {
            case 1002 -> 401;
            case 1004, 1005, 7014 -> 403;
            case 7000, 7001 -> 400;
            case 7002 -> 413;
            case 7003 -> 404;
            case 7004, 7005, 7006, 7007, 7008 -> 409;
            case 7009 -> 429;
            case 7011 -> 502;
            case 7012 -> 504;
            default -> 500;
        });
    }

    public KnowledgeException(int code, String message, int status) {
        super(message);
        this.code = code;
        this.status = status;
    }

    public int code() { return code; }
    public int status() { return status; }
}
