package com.usedcar.platform.ai;

import com.usedcar.platform.auth.RequireRole;
import com.usedcar.platform.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/reports/{reportNo}/ai")
@RequireRole({"OPERATOR"})
public class AiAssessmentController {
    private final AiAssessmentService service;

    public AiAssessmentController(AiAssessmentService service) {
        this.service = service;
    }

    public record ReviewRequest(
            @NotBlank @Size(max = 64) String assessmentId,
            @NotBlank @Pattern(regexp = "CONFIRMED|NEEDS_CORRECTION|DISMISSED") String decision,
            @NotBlank @Size(max = 500) String opinion
    ) {}

    @GetMapping
    public ApiResponse<AiAssessmentService.Result> analyze(@PathVariable String reportNo) {
        return ApiResponse.ok(service.analyze(reportNo));
    }

    @PostMapping("/review")
    public ApiResponse<AiAssessmentService.Review> review(@PathVariable String reportNo,
                                                         @Valid @RequestBody ReviewRequest request) {
        return ApiResponse.ok(service.review(reportNo, request));
    }
}
