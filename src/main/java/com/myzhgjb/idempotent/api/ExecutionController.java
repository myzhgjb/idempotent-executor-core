package com.myzhgjb.idempotent.api;

import com.myzhgjb.idempotent.engine.ExecutionService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 幂等执行器工作台 REST 接口。
 */
@RestController
@RequestMapping("/api")
public class ExecutionController {

    private final ExecutionService service;

    public ExecutionController(ExecutionService service) {
        this.service = service;
    }

    public record Submission(String businessKey, String content, String amountYuan) {
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return service.dashboard();
    }

    @GetMapping("/ledger")
    public List<Map<String, Object>> ledger() {
        return service.ledgerView();
    }

    @PostMapping("/submit")
    public Map<String, Object> submit(@RequestBody(required = false) Submission req) {
        Submission s = normalize(req);
        return service.submit(s.businessKey(), s.content(), s.amountYuan());
    }

    @PostMapping("/submit-three")
    public Map<String, Object> submitThree(@RequestBody(required = false) Submission req) {
        Submission s = normalize(req);
        return service.submitThree(s.businessKey(), s.content(), s.amountYuan());
    }

    @PostMapping("/concurrent")
    public Map<String, Object> concurrent(@RequestBody(required = false) Submission req,
                                          @RequestParam(defaultValue = "5") int threads) {
        Submission s = normalize(req);
        return service.concurrent(s.businessKey(), s.content(), s.amountYuan(), threads);
    }

    @PostMapping("/split-brain")
    public Map<String, Object> splitBrain(@RequestBody(required = false) Submission req) {
        Submission s = normalize(req);
        return service.crashAfterExternal(s.businessKey(), s.content(), s.amountYuan());
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        service.reset();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("message", "演示数据已重置");
        return m;
    }

    private static Submission normalize(Submission req) {
        if (req == null) {
            return new Submission("INV-2026-9001", "供应商=华东电子;金额=12800.00;含税=是", "12800.00");
        }
        String bk = req.businessKey() == null || req.businessKey().isBlank() ? "INV-2026-9001" : req.businessKey();
        String content = req.content() == null || req.content().isBlank()
                ? "供应商=华东电子;金额=12800.00;含税=是" : req.content();
        String amount = req.amountYuan() == null || req.amountYuan().isBlank() ? "12800.00" : req.amountYuan();
        return new Submission(bk, content, amount);
    }

    @ExceptionHandler
    public ResponseEntity<Map<String, Object>> handle(Exception e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getClass().getSimpleName());
        body.put("message", e.getMessage());
        return ResponseEntity.badRequest().body(body);
    }
}
