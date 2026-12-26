package com.tomato.dispatch;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;

@Component
@EnableScheduling
@ConditionalOnProperty(
        name = "app.dispatch.enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class DispatchWorker {

    private final DispatchQueue queue;
    private final DispatchEngine engine;

    public DispatchWorker(
            DispatchQueue queue,
            DispatchEngine engine
    ) {
        this.queue = queue;
        this.engine = engine;
    }

    @Scheduled(
            fixedDelayString =
                    "${app.dispatch.sweeper-interval-ms:2000}"
    )
    public void run() {

        var jobs = queue.claim(32);

        if (jobs.isEmpty()) {
            return;
        }

        try (var executor =
                     Executors.newVirtualThreadPerTaskExecutor()) {

            for (DispatchQueue.Lease lease : jobs) {

                executor.submit(() -> {
                    engine.process(lease);
                });
            }
        }
    }
}