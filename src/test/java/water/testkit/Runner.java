package water.testkit;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Runs every {@link Test} method in the named classes. Exit code 0 only if all pass.
 * Classes are listed explicitly (no classpath scanning): what runs is what you see.
 */
public final class Runner {

    public static void main(String[] args) throws Exception {
        int passed = 0;
        List<String> failures = new ArrayList<>();
        long t0 = System.nanoTime();

        for (String name : args) {
            Class<?> c = Class.forName(name);
            Method[] methods = c.getDeclaredMethods();
            Arrays.sort(methods, Comparator.comparing(Method::getName));
            for (Method m : methods) {
                if (!m.isAnnotationPresent(Test.class)) continue;
                String id = c.getSimpleName() + "." + m.getName();
                long s = System.nanoTime();
                try {
                    Object target = null;
                    if (!Modifier.isStatic(m.getModifiers())) {
                        var ctor = c.getDeclaredConstructor();
                        ctor.setAccessible(true);
                        target = ctor.newInstance();
                    }
                    m.setAccessible(true);
                    m.invoke(target);
                    passed++;
                    System.out.printf("  pass  %-58s %7.1f ms%n", id, (System.nanoTime() - s) / 1e6);
                } catch (InvocationTargetException e) {
                    Throwable cause = e.getCause();
                    failures.add(id + "\n      " + cause);
                    System.out.printf("  FAIL  %s%n      %s%n", id, cause);
                }
            }
        }

        System.out.printf("%n%d passed, %d failed in %.2f s%n", passed, failures.size(), (System.nanoTime() - t0) / 1e9);
        if (!failures.isEmpty()) {
            System.out.println("\nFailures:");
            failures.forEach(f -> System.out.println("  " + f));
            System.exit(1);
        }
    }
}
