package tr.edu.iyte.gradplatform.execution;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;

import org.junit.jupiter.api.Test;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class JobExecutorTest {
    @Test
    void rejectsInvalidBounds() {
        var runner = mock(JobRunner.class);
        assertThatIllegalArgumentException().isThrownBy(() -> new JobExecutor(runner, 0, 1));
        assertThatIllegalArgumentException().isThrownBy(() -> new JobExecutor(runner, 1, -1));
    }

    @Test
    void zeroQueueAllowsOnlyTheConfiguredWorkersAndNeverRunsOnTheCaller() throws Exception {
        var runner = mock(JobRunner.class);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            release.await(10, SECONDS);
            return null;
        }).when(runner).run(any());
        var executor = new JobExecutor(runner, 2, 0);
        try {
            executor.admit(UUID.randomUUID());
            executor.admit(UUID.randomUUID());
            assertThat(entered.await(5, SECONDS)).isTrue();
            assertThatThrownBy(() -> executor.admit(UUID.randomUUID())).isInstanceOf(RejectedExecutionException.class);
        } finally {
            release.countDown();
            executor.close();
        }
        assertThatThrownBy(() -> executor.admit(UUID.randomUUID())).isInstanceOf(RejectedExecutionException.class);
        verify(runner, times(2)).run(any());
    }
}
