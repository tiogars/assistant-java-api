package fr.tiogars.domaintemplate.api.tasks;

import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.execution.RetryPolicy;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;

/** Retrying a task execution re-runs the (still enabled) task, keeping RG-10's single active run. */
@Component
public class TaskRetryPolicy implements RetryPolicy {
    private final TaskService tasks;

    public TaskRetryPolicy(TaskService tasks) {
        this.tasks = tasks;
    }

    @Override
    public boolean supports(String kind) {
        return TaskService.EXECUTION_KIND.equals(kind);
    }

    @Override
    @Transactional
    public UUID retry(Map<String, Object> previous, Access.Actor actor) {
        Map<String, Object> task = tasks.load((UUID) previous.get("workspace_id"), (UUID) previous.get("task_id"),
                true);
        if (!Boolean.TRUE.equals(task.get("enabled"))) {
            throw ApiProblem.invalidState("La tâche est suspendue.");
        }
        return tasks.enqueue(task, actor.accountId(), "manual", (UUID) previous.get("id"),
                ((Number) previous.get("attempt")).intValue() + 1);
    }
}
