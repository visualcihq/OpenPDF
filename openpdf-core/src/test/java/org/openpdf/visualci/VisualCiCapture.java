package org.openpdf.visualci;

import static net.bytebuddy.matcher.ElementMatchers.hasSuperType;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.OutputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Saves the PDFs the tests build in memory, for VisualCI.
 *
 * <p>Registered through JUnit's extension auto-detection, and does nothing unless the environment variable
 * VISUALCI_OUT names a folder. Then every PdfWriter that writes to a ByteArrayOutputStream during a test saves the
 * finished PDF, when it is closed, to {@code $VISUALCI_OUT/<test class>/<test>/<n>.pdf} (the first five per test).
 * Tests that write to files are left alone. Nothing here can fail a test.
 */
public class VisualCiCapture implements BeforeEachCallback, AfterEachCallback {

    private static final String OUT = System.getenv("VISUALCI_OUT");
    private static final int MAX_PDFS = 5;

    private static volatile Path folder;
    private static final Set<Object> saved =
            Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

    static {
        if (OUT != null) {
            try {
                Instrumentation instrumentation = ByteBuddyAgent.install();
                // To read the stream a BufferedOutputStream wraps.
                instrumentation.redefineModule(OutputStream.class.getModule(), Set.of(), Map.of(),
                        Map.of("java.io", Set.of(VisualCiCapture.class.getModule())), Set.of(), Map.of());
                new AgentBuilder.Default()
                        .disableClassFormatChanges()
                        .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                        .type(named("org.openpdf.text.pdf.PdfWriter")
                                .or(hasSuperType(named("org.openpdf.text.pdf.PdfWriter"))))
                        .transform((builder, type, loader, module, domain) ->
                                builder.visit(Advice.to(CloseAdvice.class).on(named("close").and(takesArguments(0)))))
                        .installOn(instrumentation);
            } catch (Throwable e) {
                System.err.println("VisualCiCapture: " + e);
            }
        }
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        if (OUT == null) {
            return;
        }
        saved.clear();
        String name = context.getRequiredTestMethod().getName();
        String display = context.getDisplayName();
        if (display.startsWith("[") && display.indexOf(']') > 0) {
            name += "-" + display.substring(1, display.indexOf(']')); // a parameterized test's invocation index
        } else if (!display.startsWith(name + "(")) {
            name += "-" + display;
        }
        folder = Path.of(OUT, clean(context.getRequiredTestClass().getName()), clean(name));
    }

    @Override
    public void afterEach(ExtensionContext context) {
        folder = null;
    }

    private static String clean(String s) {
        String c = s.replaceAll("[^\\w.\\-]+", "-").replaceAll("^-+|-+$", "");
        return c.length() > 120 ? c.substring(0, 120) : c;
    }

    /** Called when a PdfWriter's close() returns. */
    public static void closed(Object writer) {
        Path dir = folder;
        if (dir == null || saved.size() >= MAX_PDFS || saved.contains(writer)) {
            return;
        }
        try {
            OutputStream out = (OutputStream) field(Class.forName("org.openpdf.text.DocWriter"), "os").get(writer);
            if (out == null) {
                return;
            }
            // DocWriter wraps the stream it was given in a BufferedOutputStream inside an OutputStreamCounter.
            OutputStream inner = (OutputStream) field(out.getClass(), "out").get(out);
            while (inner instanceof FilterOutputStream) {
                inner = (OutputStream) field(FilterOutputStream.class, "out").get(inner);
            }
            if (!(inner instanceof ByteArrayOutputStream bytes) || bytes.size() == 0) {
                return;
            }
            saved.add(writer);
            Files.createDirectories(dir);
            Files.write(dir.resolve(saved.size() + ".pdf"), bytes.toByteArray());
        } catch (Throwable e) {
            System.err.println("VisualCiCapture: " + e);
        }
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                // look in the superclass
            }
        }
        throw new NoSuchFieldException(name);
    }

    static class CloseAdvice {

        @Advice.OnMethodExit
        static void exit(@Advice.This Object writer) {
            VisualCiCapture.closed(writer);
        }
    }
}
