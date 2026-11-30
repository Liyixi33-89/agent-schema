package com.schema.bootstrap;

import com.schema.platform.common.web.BizException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;
import java.util.UUID;

/**
 * 数据完整性异常兜底（2026-11-30，P0 密码泄露修复）。
 *
 * ## 为什么需要这个类
 *
 * 2026-11-30 生产环境出现 12 次密码明文泄漏，日志原文：
 *
 * ```
 * ERROR ... Servlet.service() ... threw exception
 * org.springframework.dao.DataIntegrityViolationException: PreparedStatementCallback;
 *   SQL [INSERT INTO sys_user (tenant_id, account, name, password_hash, ...) VALUES (?, ...)];
 *   ERROR: null value in column "account" of relation "sys_user" violates not-null constraint
 *   Detail: Failing row contains (2, 1, null, Accept!2026, $2a$10$veb0QHqX..., null, ACTIVE, ...)
 *                                         ↑account=null  ↑name 被错填为密码明文
 * ```
 *
 * ### 泄漏链条（三层都没拦住）
 *
 * 1. **调用方字段名错**：`POST /api/org/members` 只读 `body.get("username")`，
 *    调用方传的是 `account` → `account=null`、`name=<密码明文>`。
 * 2. **DB 报错**：`account` 的 NOT NULL 约束触发 `DataIntegrityViolationException`。
 * 3. **PostgreSQL 的 `Detail:` 原样打印整行参数**，Spring 默认异常处理器
 *    把它写进 journald —— 明文密码落在 `/var/log/journal`，保留 2 周，
 *    `systemd-journal` / `adm` 组均可读。
 *
 * 第 3 步是**框架默认行为**，应用代码里没有任何一条显式打印语句，
 * 因此不能靠「审查 log.xxx 调用」发现，必须显式接管这个异常类型。
 *
 * ### 修复原则
 *
 * - **绝不输出 `e.getMessage()`**：`DataIntegrityViolationException` 的 message
 *   内嵌 PostgreSQL 的 `Detail: Failing row contains (...)` 全文。
 * - **绝不输出 cause 链**：驱动层异常同样携带 SQL 与绑定参数。
 * - 只记录「异常类名 + traceId」，够定位、不够还原数据。
 *
 * ### 为什么放在 bootstrap 而不是 platform-common
 *
 * `platform-common` 是**零第三方依赖模块**（只依赖 gson），
 * 架构规则要求它不引 Spring。此前尝试放那里直接编译失败。
 * bootstrap 是组合根，持有全部依赖，适合放跨域横切。
 *
 * ### 为什么 `@Order(LOWEST_PRECEDENCE)`
 *
 * 各域有自己的 `@RestControllerAdvice(basePackages="com.schema.xxx")`，
 * 覆盖本域异常。本类不设 basePackages（全局生效），优先级设为最低，
 * 只在**没有任何域处理器认领**时才接管——不影响既有行为。
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class DataAccessExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(DataAccessExceptionHandler.class);

    /**
     * 数据完整性冲突（唯一、非空、外键、检查约束等）。
     *
     * 响应体只给通用错误码，不含任何 SQL 或参数。
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Map<String, Object>> dataIntegrity(DataIntegrityViolationException e) {
        String traceId = UUID.randomUUID().toString();

        // ⚠️ 只记异常类名 + 最内层类型名。绝不记 message / cause.getMessage()。
        log.error("数据完整性冲突 traceId={} 类型={} 最内层={}",
                traceId, e.getClass().getSimpleName(), innermostType(e));

        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new BizException("DATA_INTEGRITY_VIOLATION",
                        "数据约束冲突，请检查必填项或唯一性").body(traceId));
    }

    /** 取最内层异常类名作为排查线索——不取 message（含 SQL 与参数）。 */
    private String innermostType(Throwable e) {
        Throwable cur = e;
        Throwable last = e;
        for (int i = 0; i < 8 && cur != null; i++) {
            last = cur;
            cur = cur.getCause();
        }
        return last.getClass().getSimpleName();
    }
}