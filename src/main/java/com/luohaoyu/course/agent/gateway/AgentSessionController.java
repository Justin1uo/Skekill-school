package com.luohaoyu.course.agent.gateway;

import com.luohaoyu.course.agent.session.AgentSessionService;
import com.luohaoyu.course.agent.session.SessionCredential;
import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.ErrorCode;
import com.luohaoyu.course.common.Result;
import com.luohaoyu.course.domain.entity.Student;
import com.luohaoyu.course.mapper.StudentMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 开发/演示用会话签发入口（M2）。
 *
 * ★ 为什么需要它：选课系统本身没有登录模块，而 Agent 工具必须凭"不透明会话凭据"
 *   访问，否则无法验证会话隔离。此接口模拟"登录态 → 签发会话"这一步：
 *   入参 studentId 仅在这里出现，返回随机 sessionToken；之后所有工具调用只认 header
 *   里的 token，不再接收 studentId。
 * ★ 安全边界：真实部署必须关闭此入口（AGENT_SESSION_ISSUE=false）或接入登录鉴权，
 *   由登录态确认学生身份后调用 AgentSessionService.bind。当前作为本地演示入口。
 */
@RestController
@RequestMapping("/api/agent/session")
@RequiredArgsConstructor
public class AgentSessionController {

    private final AgentSessionService sessionService;
    private final StudentMapper studentMapper;

    @Value("${agent.session.issue-enabled:true}")
    private boolean issueEnabled;

    @PostMapping
    public Result<Map<String, Object>> bind(@RequestBody(required = false) Map<String, Object> body) {
        if (!issueEnabled) {
            throw new BizException(ErrorCode.AGENT_FORBIDDEN, "会话签发接口已关闭，请通过登录态获取会话");
        }
        Long studentId = parseStudentId(body == null ? null : body.get("studentId"));
        Student student = studentMapper.selectById(studentId);
        if (student == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "学生不存在: " + studentId);
        }
        SessionCredential credential = sessionService.bind(studentId);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sessionToken", credential.sessionToken());
        data.put("sessionId", credential.sessionId());
        data.put("expiresInSeconds", credential.expiresInSeconds());
        data.put("header", "X-Agent-Session");
        data.put("note", "开发/演示用签发入口：模拟登录态换取会话；token 仅本次返回，服务端只存 SHA-256 摘要");
        return Result.ok(data);
    }

    private Long parseStudentId(Object raw) {
        if (raw == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "缺少 studentId");
        }
        try {
            long id;
            if (raw instanceof Number n) {
                id = n.longValue();
            } else {
                id = Long.parseLong(String.valueOf(raw).trim());
            }
            if (id <= 0) {
                throw new BizException(ErrorCode.PARAM_ERROR, "studentId 必须为正整数");
            }
            return id;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException(ErrorCode.PARAM_ERROR, "studentId 必须为正整数");
        }
    }
}
