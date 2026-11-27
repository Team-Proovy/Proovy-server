package com.proovy.domain.run.dispatch;

import io.swagger.v3.oas.annotations.Hidden;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Cloud Tasks 인증 내부 워커 엔드포인트(task 2.38).
 * {@link InternalWorkerSecurityConfig}의 OIDC 필터를 통과한 요청만 도달한다.
 */
@Hidden
@RestController
@RequestMapping("/internal/v1/worker")
public class InternalRunWorkerController {

    private final InternalRunWorkerService workerService;

    public InternalRunWorkerController(InternalRunWorkerService workerService) {
        this.workerService = workerService;
    }

    @PostMapping(value = "/wakes", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> wake(@RequestBody RunWakePayload payload) {
        InternalRunWorkerService.WakeHttpResult result = workerService.handleWake(payload);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("outcome", result.outcome());
        if (result.runId() != null) {
            body.put("runId", result.runId().toString());
        }
        return ResponseEntity.status(result.status()).body(body);
    }
}
