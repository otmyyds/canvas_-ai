package com.picturecreate.doccanvas.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.picturecreate.doccanvas.domain.AiTask;
import com.picturecreate.doccanvas.domain.AiTaskStatus;
import com.picturecreate.doccanvas.domain.AiTaskStep;
import com.picturecreate.doccanvas.domain.AiTaskStepStatus;
import com.picturecreate.doccanvas.domain.AiTaskType;

public final class AiTaskDtos {

    private AiTaskDtos() {
    }

    public record AiTaskResponse(
            UUID id,
            UUID boardId,
            AiTaskType type,
            String prompt,
            AiTaskStatus status,
            int progress,
            String currentStep,
            boolean abortRequested,
            String resultJson,
            String errorMessage,
            Instant startedAt,
            Instant finishedAt,
            Instant createdAt,
            List<AiTaskStepResponse> steps,
            long modelCalls,
            long toolCalls,
            long totalTokens,
            long branchCount) {

        public static AiTaskResponse from(AiTask task, List<AiTaskStep> steps) {
            return from(task, steps, 0, 0, 0, 0);
        }

        /** 带成本信息的任务详情：模型调用与 token 只汇总顶层运行，分支数按 Worker 运行计数 */
        public static AiTaskResponse from(AiTask task, List<AiTaskStep> steps, long modelCalls, long toolCalls,
                long totalTokens, long branchCount) {
            return new AiTaskResponse(task.getId(), task.getBoardId(), task.getType(), task.getPrompt(),
                    task.getStatus(), task.getProgress(), task.getCurrentStep(), task.isAbortRequested(),
                    task.getResultJson(), task.getErrorMessage(), task.getStartedAt(), task.getFinishedAt(),
                    task.getCreatedAt(), steps.stream().map(AiTaskStepResponse::from).toList(), modelCalls,
                    toolCalls, totalTokens, branchCount);
        }
    }

    public record AiTaskStepResponse(
            UUID id,
            int seq,
            AiTaskType stepType,
            String title,
            String description,
            AiTaskStepStatus status,
            int progress,
            String message,
            List<String> workLogs,
            String resultMessage,
            String errorMessage,
            Instant startedAt,
            Instant finishedAt,
            Instant createdAt) {

        public static AiTaskStepResponse from(AiTaskStep step) {
            return new AiTaskStepResponse(step.getId(), step.getSeq(), step.getStepType(), step.getTitle(),
                    step.getDescription(), step.getStatus(), step.getProgress(), step.getMessage(), step.getWorkLogs(),
                    step.getResultMessage(), step.getErrorMessage(), step.getStartedAt(), step.getFinishedAt(),
                    step.getCreatedAt());
        }
    }
}
