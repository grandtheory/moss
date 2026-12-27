package io.github.grandtheory.moss.application;

/**
 * 一条会话的归属事实：它属于哪个项目，或者它是不是主会话 / 无项目。
 *
 * @param sessionId 会话 id
 * @param taskId 项目 id；MAIN 或未归属时为 null
 * @param taskTitle 项目标题；没有项目时为 null
 * @param archived 项目是否已归档；没有项目时为 false
 */
public record SessionProject(String sessionId, String taskId, String taskTitle, boolean archived) {

    public boolean hasProject() {
        return taskId != null;
    }
}
