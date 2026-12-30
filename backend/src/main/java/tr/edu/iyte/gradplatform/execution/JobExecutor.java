package tr.edu.iyte.gradplatform.execution;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class JobExecutor {
    private final ThreadPoolExecutor pool;
    private final JobRunner runner;

    JobExecutor(JobRunner runner, @Value("${iyte.execution.workers}") int workers,
                @Value("${iyte.execution.queue-capacity}") int capacity) {
        if (workers < 1 || capacity < 0) {
            throw new IllegalArgumentException("Expected positive execution workers and nonnegative queue capacity");
        }
        this.runner = runner;
        pool = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
                capacity == 0 ? new SynchronousQueue<>() : new ArrayBlockingQueue<>(capacity),
                Thread.ofPlatform().name("iyte-job-", 1).factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    void admit(UUID jobId) {
        pool.execute(() -> runner.run(jobId));
    }

    @PreDestroy
    void close() {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(15, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
