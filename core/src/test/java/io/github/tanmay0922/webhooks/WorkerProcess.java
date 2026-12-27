package io.github.tanmay0922.webhooks;

import java.time.Duration;
import java.util.List;

/** A copy of the app in its own process, so a test can kill it for real. */
final class WorkerProcess {
    static final Dispatcher.Options OPTIONS = new Dispatcher.Options(64, Duration.ofSeconds(2), Duration.ofSeconds(8),
            Duration.ofMillis(100), Duration.ofSeconds(5), Duration.ofDays(1),
            new RetryPolicy(java.util.Collections.nCopies(8, Duration.ofMillis(500)), Duration.ofSeconds(5)));

    private WorkerProcess() {}

    public static void main(String[] args) throws InterruptedException {
        var dispatcher = new Dispatcher(Db.open(8), Db.CIPHER, UrlPolicy.unsafeAllowAll(), OPTIONS);
        Runtime.getRuntime().addShutdownHook(new Thread(dispatcher::close));
        dispatcher.start();
        Thread.sleep(Long.MAX_VALUE);
    }

    static Process start() throws java.io.IOException {
        return new ProcessBuilder(List.of(ProcessHandle.current().info().command().orElse("java"),
                "-cp", System.getProperty("java.class.path"), WorkerProcess.class.getName()))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }
}
