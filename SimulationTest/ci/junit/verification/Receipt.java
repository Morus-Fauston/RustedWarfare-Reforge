package verification;

import java.io.*;
import java.lang.reflect.Method;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.extension.*;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.UriSource;
import org.junit.platform.launcher.*;

/** One stream per Gradle worker. Template invocation IDs are transport keys, never display names. */
public final class Receipt implements TestExecutionListener, InvocationInterceptor {
    private static final Map<String,String> cases = new ConcurrentHashMap<>();
    private final Map<String,Long> starts = new ConcurrentHashMap<>();
    private TestPlan plan;
    private final String run = System.getProperty("ledger.invocation");

    @Override public void interceptTestTemplateMethod(Invocation<Void> invocation,
            ReflectiveInvocationContext<Method> method, ExtensionContext context) throws Throwable {
        if (run != null) {
            var args = method.getArguments();
            if (args.isEmpty() || !(args.get(0) instanceof String id) || !id.matches("[A-Za-z0-9._-]+"))
                throw new IllegalArgumentException("Expected a stable caseId as first test argument");
            cases.put(context.getUniqueId(), id);
        }
        invocation.proceed();
    }

    @Override public void testPlanExecutionStarted(TestPlan value) { plan = value; }
    @Override public void executionStarted(TestIdentifier test) { starts.put(test.getUniqueId(), System.nanoTime()); }
    @Override public void executionSkipped(TestIdentifier test, String reason) { record(test, "SKIPPED"); }
    @Override public void executionFinished(TestIdentifier test, TestExecutionResult result) {
        record(test, result.getStatus().name());
    }

    private synchronized void record(TestIdentifier test, String status) {
        if (run == null) return;
        var id = test.getUniqueId();
        var start = starts.remove(id);
        if (!test.isTest() && status.equals("SUCCESSFUL")) return;
        var key = cases.remove(id);
        if (test.getSource().orElse(null) instanceof UriSource source && "case".equals(source.getUri().getScheme()))
            key = source.getUri().getSchemeSpecificPart();
        var parent = plan.getParent(test).map(TestIdentifier::getUniqueId).orElse("");
        long elapsed = start == null ? 0 : (System.nanoTime() - start) / 1_000_000;
        var line = String.join("\t", run, System.getProperty("fixture.digest"), id, parent,
            Objects.toString(key, ""), status, Long.toString(elapsed)) + "\n";
        try {
            var file = Path.of(System.getProperty("ledger.output"), ProcessHandle.current().pid() + ".tsv");
            Files.writeString(file, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException error) { throw new UncheckedIOException(error); }
    }
}
