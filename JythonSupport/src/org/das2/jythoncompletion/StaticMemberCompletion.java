package org.das2.jythoncompletion;

import java.beans.Introspector;
import java.beans.PropertyDescriptor;
import java.beans.IntrospectionException;
import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

/** Reflection-only member discovery. Never constructs or evaluates a receiver. */
public final class StaticMemberCompletion {
    private StaticMemberCompletion() {}

    public static final class Candidate {
        public final String name;
        public final Method method;
        public final Field field;
        public final boolean property;
        Candidate(String name, Method method, Field field, boolean property) {
            this.name = name;
            this.method = method;
            this.field = field;
            this.property = property;
        }
    }

    public static List<Candidate> complete(Class<?> type, String prefix) {
        List<Candidate> result = new ArrayList<>();
        if (type == null || type.isPrimitive()) return result;
        // Also cover Graphics obtained outside an inherited callback.
        if (type == java.awt.Graphics.class) type = java.awt.Graphics2D.class;
        Set<Method> hidden = new HashSet<>();
        Set<String> names = new HashSet<>();
        try {
            for (PropertyDescriptor p : Introspector.getBeanInfo(type, Introspector.IGNORE_ALL_BEANINFO).getPropertyDescriptors()) {
                Method read = p.getReadMethod(), write = p.getWriteMethod();
                if (read == null || Modifier.isStatic(read.getModifiers()) || p.getName().equals("class")) continue;
                if (p.getName().startsWith(prefix)) {
                    result.add(new Candidate(p.getName(), read, null, true));
                    names.add(p.getName());
                }
                // Preserve explicit getter/setter completion when explicitly typed.
                if (write != null && !prefix.startsWith("get") && !prefix.startsWith("set") && !prefix.startsWith("is")) {
                    hidden.add(read);
                    hidden.add(write);
                }
            }
        } catch (IntrospectionException ex) {
            // Methods and fields are still useful.
        }
        for (Field f : type.getFields()) {
            if (f.getName().startsWith(prefix) && names.add(f.getName()))
                result.add(new Candidate(f.getName(), null, f, false));
        }
        Set<String> signatures = new HashSet<>();
        for (Method m : type.getMethods()) {
            if (m.isBridge() || m.isSynthetic() || hidden.contains(m) || !m.getName().startsWith(prefix)) continue;
            String key = m.getName()+Arrays.toString(m.getParameterTypes());
            if (signatures.add(key)) result.add(new Candidate(m.getName(), m, null, false));
        }
        result.sort(Comparator.comparing((Candidate c)->c.name)
                .thenComparing(c->c.method == null ? "" : c.method.toGenericString()));
        return result;
    }
}
