package com.axonlink.ai.replay.dbcompare.service;

import com.axonlink.ai.replay.dbcompare.dto.BdTssBackfillResult.Item;
import com.axonlink.ai.replay.dbcompare.dto.BdTssBackfillResult.Status;
import com.axonlink.ai.replay.dbcompare.service.BdTssBackfillScript.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

import java.sql.SQLException;

/** Per-line context. Report the failed operation without exposing JDBC messages or uploaded SQL. */
final class BdTssBackfillAttempt {
    private static final Logger log = LoggerFactory.getLogger(BdTssBackfillAttempt.class);
    final Row row;
    String step = "读取登记";

    BdTssBackfillAttempt(Row row) {
        this.row = row;
    }

    Item result(Status status, String message) {
        return new Item(row.lineNumber(), row.identity().sourceTableName(), row.identity().comparisonCode(), status, message);
    }

    Item failed(RuntimeException failure) {
        if (failure instanceof ReplayDatabaseComparisonPartitionForbiddenException) {
            return result(Status.FAILED, "无权修改" + step + "，请恢复原值或联系有权限的用户回补");
        }
        if (failure instanceof IllegalArgumentException || failure instanceof ReplayBaseDatabaseUnavailableException
                || failure instanceof ReplayBasePrimaryKeyMissingException || failure instanceof ReplayBasePrimaryKeysRequiredException
                || failure instanceof ReplayDatabaseComparisonVersionConflictException) {
            if (failure.getMessage() != null && !failure.getMessage().isBlank()) {
                return result(Status.FAILED, failure.getMessage());
            }
        }
        if (failure instanceof ReplayDatabaseComparisonScopeException scope && !scope.errors().isEmpty()) {
            return result(Status.FAILED, "比对范围校验失败：" + scope.errors().get(0).reason());
        }
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(failure);
        String state = cause instanceof SQLException sql && sql.getSQLState() != null
                && sql.getSQLState().matches("[0-9A-Z]{5}") ? sql.getSQLState() : "";
        log.error("BD 回补第 {} 行{}失败，SQLSTATE={}，异常类型={}，位置={}", row.lineNumber(), step, state,
                cause.getClass().getName(), cause.getStackTrace().length == 0 ? "" : cause.getStackTrace()[0]);
        String reason = "请按脚本行号检查服务日志后重试";
        if (failure instanceof DataAccessException || failure instanceof TransactionException) {
            reason = switch (state) {
                case "22001" -> "字段内容过长，请核对配置名称、备注和查询长度";
                case "23000", "23505" -> "违反数据库约束，请检查重复值和必填字段";
                case "40001", "40P01" -> "数据库并发写入冲突，请刷新后重试";
                case "42S02", "42S22", "42703", "42P01" -> "表或字段不存在，请核对结果库升级脚本";
                default -> "请按脚本行号检查数据库连接、约束和服务日志";
            };
        }
        String detail = state.isEmpty() ? "" : "（SQLSTATE " + state + "）";
        return result(Status.FAILED, step + "失败" + detail + "，" + reason);
    }
}
