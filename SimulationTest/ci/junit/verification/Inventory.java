package verification;

import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.platform.commons.annotation.Testable;
import org.junit.platform.commons.support.*;
import org.junit.platform.engine.discovery.*;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.*;
import org.junit.platform.launcher.core.*;

/** Enumerate the compiled and Jupiter views independently, including inherited and nested methods. */
public final class Inventory {
    private final PrintWriter out;
    private Inventory(PrintWriter out) { this.out = out; }

    private static String key(Class<?> owner, Method method) {
        String types = Arrays.stream(method.getParameterTypes()).map(Class::getName).collect(Collectors.joining(","));
        return owner.getName() + "#" + method.getName() + "(" + types + ")";
    }

    private void scan(Path root) throws Exception {
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".class")).sorted().toList()) {
                String name = root.relativize(file).toString().replace(File.separatorChar, '.');
                name = name.substring(0, name.length() - 6);
                if (name.equals("module-info") || name.endsWith("package-info")) continue;
                Class<?> type = Class.forName(name, false, getClass().getClassLoader());
                if (type.isSynthetic() || type.isInterface() || Modifier.isAbstract(type.getModifiers())) continue;
                var methods = ReflectionSupport.findMethods(type,
                    m -> !m.isBridge() && !m.isSynthetic() && AnnotationSupport.isAnnotated(m, Testable.class),
                    HierarchyTraversalMode.TOP_DOWN);
                for (Method method : methods) out.println("compiled\t" + key(type, method));
            }
        }
    }

    private void discover(Set<Path> roots) {
        var query = LauncherDiscoveryRequestBuilder.request()
            .selectors(DiscoverySelectors.selectClasspathRoots(roots))
            .filters(ClassNameFilter.includeClassNamePatterns(".*")).build();
        var plan = LauncherFactory.create().discover(query);
        for (var engine : plan.getRoots()) {
            for (var id : plan.getDescendants(engine)) {
                if (!(id.getSource().orElse(null) instanceof MethodSource source)) {
                    if (id.isTest()) throw new IllegalStateException("Unsupported source " + id.getUniqueId());
                    continue;
                }
                var method = source.getJavaMethod();
                var tags = id.getTags().stream().map(t -> t.getName()).sorted().collect(Collectors.joining(","));
                var values = method.getAnnotation(ValueSource.class);
                var explicit = method.getAnnotation(CaseIds.class);
                String[] ids = explicit != null ? explicit.value() : values == null ? new String[0] : values.strings();
                for (var value : ids) {
                    if (!value.matches("[a-zA-Z0-9._-]+")) throw new IllegalArgumentException("Invalid case ID on " + method);
                }
                var owner = source.getJavaClass();
                while (AnnotationSupport.isAnnotated(owner, Nested.class)) owner = owner.getEnclosingClass();
                out.println(String.join("\t", "discovered", key(source.getJavaClass(), method),
                    owner.getName(), id.getUniqueId(), id.isTest() ? "test" : "template", tags, String.join(",", ids)));
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var roots = Arrays.stream(args).skip(1).map(Path::of).filter(Files::isDirectory)
            .collect(Collectors.toCollection(LinkedHashSet::new));
        if (roots.isEmpty()) throw new IllegalArgumentException("Missing compiled test roots");
        Path file = Path.of(args[0]);
        Files.createDirectories(file.getParent());
        try (var out = new PrintWriter(Files.newBufferedWriter(file, StandardOpenOption.CREATE_NEW))) {
            var inventory = new Inventory(out);
            for (var root : roots) inventory.scan(root);
            inventory.discover(roots);
            if (out.checkError()) throw new IOException(file.toString());
        }
    }
}
