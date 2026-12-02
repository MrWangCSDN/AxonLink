package com.axonlink.ai.daoindex.controller;

import com.axonlink.ai.daoindex.sqlinspect.service.SlowSqlAiReportService;
import com.axonlink.ai.daoindex.sqlinspect.service.SlowSqlAiReportService.ResultRequest;
import com.axonlink.ai.daoindex.sqlinspect.service.SlowSqlAiReportService.RunRequest;
import com.axonlink.common.R;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.Map;

@RestController
@RequestMapping("/api/ai/dao-index/slow-sql/ai")
public class SlowSqlAiReportController {
    private final SlowSqlAiReportService service;

    public SlowSqlAiReportController(SlowSqlAiReportService service) {
        this.service = service;
    }

    @GetMapping("/agent/rounds")
    public R<Map<String, Object>> rounds(@RequestParam(defaultValue = "1") int page,
                                         @RequestParam(defaultValue = "50") int size) {
        return R.ok(service.rounds(page, size));
    }

    @PostMapping("/agent/runs")
    public R<Map<String, Object>> openRun(@RequestBody RunRequest request) {
        return R.ok(service.openRun(request));
    }

    @GetMapping("/agent/runs/{runId}/targets")
    public R<Map<String, Object>> targets(@PathVariable long runId,
                                          @RequestParam(defaultValue = "1") int page,
                                          @RequestParam(defaultValue = "50") int size) {
        return R.ok(service.targets(runId, page, size));
    }

    @PutMapping("/agent/runs/{runId}/targets/{targetId}/result")
    public R<Map<String, Object>> save(@PathVariable long runId, @PathVariable long targetId,
                                       @RequestBody ResultRequest result) {
        return R.ok(service.save(runId, targetId, result));
    }

    @GetMapping("/observations")
    public R<Map<String, Object>> observations(@RequestParam String round,
                                               @RequestParam(required = false) String serviceName,
                                               @RequestParam(required = false) String abstractHash,
                                               @RequestParam(defaultValue = "1") int page,
                                               @RequestParam(defaultValue = "50") int size) {
        return R.ok(service.roundObservations(round, serviceName, abstractHash, page, size));
    }

    @GetMapping("/report")
    public R<Map<String, Object>> report(@RequestParam(required = false) LocalDate weekStart,
                                         @RequestParam(required = false) String round,
                                         @RequestParam(required = false) Long runId,
                                         @RequestParam(required = false) String serviceName,
                                         @RequestParam(required = false) String abstractHash,
                                         @RequestParam(defaultValue = "false") boolean ledgerView,
                                         @RequestParam(defaultValue = "1") int page,
                                         @RequestParam(defaultValue = "50") int size) {
        return R.ok(service.report(weekStart, round, runId, serviceName, abstractHash, page, size, ledgerView));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<R<Void>> rejected(ResponseStatusException ex) {
        int code = ex.getStatusCode().value();
        return ResponseEntity.status(code).body(R.fail(code, ex.getReason(), null));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<R<Void>> invalid(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(R.fail(400, ex.getMessage(), null));
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<R<Void>> invalidFormat() {
        return ResponseEntity.badRequest().body(R.fail(400, "请核对参数格式，报告周使用 YYYY-MM-DD", null));
    }

    @ExceptionHandler(TransientDataAccessException.class)
    public ResponseEntity<R<Void>> busy() {
        return ResponseEntity.status(503).body(R.fail(503, "结果库暂时繁忙，请重试同一请求", null));
    }
}
