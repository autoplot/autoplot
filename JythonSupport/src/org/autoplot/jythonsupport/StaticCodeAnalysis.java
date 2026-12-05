package org.autoplot.jythonsupport;

import java.util.*;
import java.util.List;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Field;
import java.lang.reflect.Array;
import java.beans.Introspector;
import java.beans.PropertyDescriptor;
import org.python.core.*;
import org.python.parser.SimpleNode;
import org.python.parser.ast.*;
import org.python.parser.ast.Module;
import org.python.util.InteractiveInterpreter;

/** Conservative static analysis for the Jython 2.2 AST. Never executes user code. */
public class StaticCodeAnalysis {
    /** Null-safe traversal helpers for the original Jython AST visitor. */
    private static abstract class Walker extends VisitorBase {
        @Override
        protected Object unhandled_node(SimpleNode node) {
            return null;
        }
        @Override
        public void traverse(SimpleNode node) throws Exception {
            node.traverse(this);
        }
        void walk(SimpleNode node) throws Exception {
            if (node != null) node.accept(this);
        }
        void walk(SimpleNode[] nodes) throws Exception {
            if (nodes != null) for (SimpleNode node : nodes) walk(node);
        }
    }

    private static String imported(aliasType a, boolean from) {
        return a.asname != null ? a.asname : from ? a.name : a.name.split("\\.")[0];
    }

    /** Collect declarations without descending into nested lexical scopes. */
    private static class Declarations extends Walker {
        final Set<String> names = new HashSet<>();
        final Set<String> globals = new HashSet<>();
        @Override
        public Object visitName(Name n) {
            if (n.ctx != Name.Load) names.add(n.id);
            return null;
        }
        @Override
        public Object visitGlobal(Global n) {
            globals.addAll(Arrays.asList(n.names));
            return null;
        }
        @Override
        public Object visitFunctionDef(FunctionDef n) {
            names.add(n.name);
            return null;
        }
        @Override
        public Object visitClassDef(ClassDef n) {
            names.add(n.name);
            return null;
        }
        @Override
        public Object visitLambda(Lambda n) {
            return null;
        }
        @Override
        public Object visitImport(Import n) {
            for (aliasType a : n.names) names.add(imported(a, false));
            return null;
        }
        @Override
        public Object visitImportFrom(ImportFrom n) {
            for (aliasType a : n.names) names.add(imported(a, true));
            return null;
        }
    }

    /** Lexical declarations and assignment history, shared by all paths in a scope. */
    private static class Scope {
        final Scope parent;
        final Declarations declarations;
        final Map<String, Set<SimpleNode>> writes = new LinkedHashMap<>();
        final Set<String> reads = new HashSet<>();
        final Set<String> external = new HashSet<>();
        final Set<SimpleNode> used = new HashSet<>();
        final Set<SimpleNode> overwritten = new HashSet<>();
        final boolean function;
        Scope(Scope parent, Declarations declarations, boolean function) {
            this.parent = parent;
            this.declarations = declarations;
            this.function = function;
        }
    }

    /** Flow state: definitely assigned names and definitely non-callable values. */
    private static class Flow {
        final Set<String> defined = new HashSet<>();
        final Set<String> nonCallable = new HashSet<>();
        final Map<String, JavaValue> javaValues = new HashMap<>();
        final Map<String, ValueKind> kinds = new HashMap<>();
        final Map<String, FunctionDef> signatures = new HashMap<>();
        final Map<String, Set<SimpleNode>> reaching = new HashMap<>();
        boolean dynamic;
        boolean reachable = true;
        Flow copy() {
            Flow f = new Flow();
            f.defined.addAll(defined);
            f.nonCallable.addAll(nonCallable);
            f.kinds.putAll(kinds);
            f.javaValues.putAll(javaValues);
            f.signatures.putAll(signatures);
            for (Map.Entry<String, Set<SimpleNode>> e : reaching.entrySet())
                f.reaching.put(e.getKey(), new HashSet<>(e.getValue()));
            f.dynamic = dynamic;
            f.reachable = reachable;
            return f;
        }
        // A name is definite only if it is defined on every reachable incoming path.
        // Reaching assignments, in contrast, are combined by union.
        static Flow merge(Flow a, Flow b) {
            if (!a.reachable) return b.copy();
            if (!b.reachable) return a.copy();
            Flow f = a.copy();
            f.defined.retainAll(b.defined);
            for (Map.Entry<String, Set<SimpleNode>> e : b.reaching.entrySet())
                f.reaching.computeIfAbsent(e.getKey(), k -> new HashSet<>()).addAll(e.getValue());
            f.nonCallable.retainAll(b.nonCallable);
            f.javaValues.entrySet().removeIf(e -> !e.getValue().equals(b.javaValues.get(e.getKey())));
            f.kinds.entrySet().removeIf(e -> b.kinds.get(e.getKey()) != e.getValue());
            f.signatures.entrySet().removeIf(e -> b.signatures.get(e.getKey()) != e.getValue());
            f.dynamic |= b.dynamic;
            return f;
        }
    }

    /** Only types whose operation support is known without executing user code. */
    private enum ValueKind {
        FUNCTION, NUMBER, NONE, IMMUTABLE_SEQUENCE, MUTABLE_CONTAINER, UNKNOWN
    }

    /** A Java class reference, or an instance with a known declared type. */
    private static final class JavaValue {
        final Class<?> type;
        final boolean classReference;
        JavaValue(Class<?> type, boolean classReference) {
            this.type = type;
            this.classReference = classReference;
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof JavaValue)) return false;
            JavaValue v = (JavaValue) other;
            return type == v.type && classReference == v.classReference;
        }
        @Override public int hashCode() {
            return type.hashCode() * 31 + (classReference ? 1 : 0);
        }
    }

    /** Reflection diagnostics describe the declared Java API, not runtime subclasses. */
    public static final class JavaDiagnostic {
        public final SimpleNode node;
        public final String message;
        JavaDiagnostic(SimpleNode node, String message) {
            this.node = node;
            this.message = message;
        }
    }

    public static final class AnalysisResult {
        public final List<JavaDiagnostic> javaDiagnostics = new ArrayList<>();
        /** Invalid indexing, item assignment, or attribute access on known values. */
        public final List<SimpleNode> discardedComparisons = new ArrayList<>();
        public final List<SimpleNode> duplicateKeys = new ArrayList<>();
        public final List<SimpleNode> unreachable = new ArrayList<>();
        public final List<SimpleNode> argumentErrors = new ArrayList<>();
        public final List<SimpleNode> unpackingErrors = new ArrayList<>();
        public final List<SimpleNode> invalidOperations = new ArrayList<>();
        public final List<SimpleNode> undefined = new ArrayList<>();
        public final List<SimpleNode> unused = new ArrayList<>();
        public final List<SimpleNode> nonCallable = new ArrayList<>();
    }

    private static class Analyzer extends Walker {
        final AnalysisResult result = new AnalysisResult();
        final Set<String> predefined;
        final Set<String> functions;
        final Map<String, List<Method>> javaFunctions;
        final Map<Class<?>, Method[]> methodCache = new HashMap<>();
        final List<Scope> scopes = new ArrayList<>();
        Scope scope;
        int complexDepth;
        Flow flow = new Flow();
        Analyzer(Set<String> predefined, Set<String> functions, Map<String, List<Method>> javaFunctions) {
            this.predefined = predefined;
            this.functions = functions;
            this.javaFunctions = javaFunctions;
        }
        /** Resolve a name to its lexical owner, honoring explicit global declarations. */
        Scope owner(String name) {
            Scope s = scope;
            if (s.declarations.globals.contains(name)) {
                while (s.parent != null) s = s.parent;
                return s;
            }
            while (s.parent != null && !s.declarations.names.contains(name)) s = s.parent;
            return s;
        }
        void read(Name n) {
            Scope s = owner(n.id);
            s.reads.add(n.id);
            if (s != scope) s.external.add(n.id);
            Set<SimpleNode> defs = flow.reaching.get(n.id);
            if (defs != null) s.used.addAll(defs);
            boolean local = s == scope && scope.function && scope.declarations.names.contains(n.id)
                    && !scope.declarations.globals.contains(n.id);
            boolean known = flow.defined.contains(n.id) || (!local && predefined.contains(n.id));
            if (s != scope) known |= s.declarations.names.contains(n.id);
            if (!known && !flow.dynamic && flow.reachable) result.undefined.add(n);
        }
        /** Record a new definition and retire definitions overwritten on this path. */
        void bind(String name, SimpleNode node, boolean literal) {
            Scope s = owner(name);
            if (node != null) s.writes.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(node);
            if (s != scope) s.external.add(name);
            Set<SimpleNode> previous = flow.reaching.get(name);
            if (previous != null && complexDepth == 0 && !flow.dynamic && flow.reachable)
                s.overwritten.addAll(previous);
            Set<SimpleNode> next = new HashSet<>();
            if (node != null) next.add(node);
            flow.reaching.put(name, next);
            if (complexDepth > 0 && node != null) s.used.add(node);
            flow.defined.add(name);
            flow.kinds.remove(name);
            flow.javaValues.remove(name);
            flow.signatures.remove(name);
            if (literal) flow.nonCallable.add(name);
            else flow.nonCallable.remove(name);
        }
        void target(exprType n, boolean literal) throws Exception {
            if (n instanceof Name) bind(((Name)n).id, n, literal);
            else if (n instanceof Tuple) for (exprType e : ((Tuple)n).elts) target(e, false);
            else if (n instanceof org.python.parser.ast.List)
                for (exprType e : ((org.python.parser.ast.List)n).elts) target(e, false);
            else walk(n);
        }
        @Override
        public Object visitName(Name n) {
            if (n.ctx == Name.Load) read(n);
            else if (n.ctx == Name.Del) {
                read(n);
                flow.defined.remove(n.id);
                flow.nonCallable.remove(n.id);
                flow.kinds.remove(n.id);
                flow.javaValues.remove(n.id);
                flow.signatures.remove(n.id);
            }
            else bind(n.id, n, false);
            return null;
        }
        @Override
        public Object visitAssign(Assign n) throws Exception {
            walk(n.value);
            Integer length = tupleLength(n.value);
            for (exprType target : n.targets) {
                Integer expected = literalLength(target);
                if (flow.reachable && length != null && expected != null
                        && !length.equals(expected)) {
                    result.unpackingErrors.add(target);
                }
            }
            ValueKind kind = kindOf(n.value);
            JavaValue javaValue = javaValue(n.value);
            for (exprType t : n.targets) {
                target(t, false);
                if (t instanceof Name && javaValue != null) {
                    flow.javaValues.put(((Name) t).id, javaValue);
                }
                if (t instanceof Name && kind != ValueKind.UNKNOWN) {
                    flow.kinds.put(((Name) t).id, kind);
                }
            }
            return null;
        }
        @Override
        public Object visitAugAssign(AugAssign n) throws Exception {
            if (n.target instanceof Name) read((Name)n.target);
            else walk(n.target);
            walk(n.value);
            target(n.target, false);
            return null;
        }
        /** Resolve only stable, known values. Unknown Java objects are not guessed. */
        ValueKind kindOf(exprType expression) {
            if (expression instanceof Num) return ValueKind.NUMBER;
            if (expression instanceof Str || expression instanceof Tuple) {
                return ValueKind.IMMUTABLE_SEQUENCE;
            }
            if (expression instanceof org.python.parser.ast.List || expression instanceof Dict) {
                return ValueKind.MUTABLE_CONTAINER;
            }
            if (expression instanceof Lambda) return ValueKind.FUNCTION;
            if (!(expression instanceof Name) || flow.dynamic) {
                return ValueKind.UNKNOWN;
            }
            String name = ((Name) expression).id;
            ValueKind known = complexDepth == 0 ? flow.kinds.get(name) : null;
            if (known != null) return known;
            // A declaration anywhere in an enclosing scope may shadow a predefined name.
            for (Scope s = scope; s != null; s = s.parent) {
                if (s.declarations.names.contains(name) || s.declarations.globals.contains(name)) {
                    return ValueKind.UNKNOWN;
                }
            }
            if (predefined.contains(name)) {
                if ("None".equals(name)) return ValueKind.NONE;
                if (functions.contains(name)) return ValueKind.FUNCTION;
            }
            return ValueKind.UNKNOWN;
        }

        @Override
        public Object visitCall(Call n) throws Exception {
            checkJavaCall(n);
            FunctionDef definition = signature(n.func);
            if (flow.reachable && definition != null && invalidArguments(n, definition.args)) {
                result.argumentErrors.add(n);
            }
            ValueKind kind = kindOf(n.func);
            if (flow.reachable && kind != ValueKind.UNKNOWN && kind != ValueKind.FUNCTION) {
                result.nonCallable.add(n);
            }
            n.traverse(this);
            return null;
        }

        @Override
        public Object visitSubscript(Subscript n) throws Exception {
            ValueKind kind = kindOf(n.value);
            boolean mutation = n.ctx != Name.Load;
            if (flow.reachable && (kind == ValueKind.FUNCTION || kind == ValueKind.NUMBER
                    || kind == ValueKind.NONE || (mutation && kind == ValueKind.IMMUTABLE_SEQUENCE))) {
                if (!result.invalidOperations.contains(n)) result.invalidOperations.add(n);
            }
            n.traverse(this);
            return null;
        }

        @Override
        public Object visitAttribute(Attribute n) throws Exception {
            if (flow.reachable && kindOf(n.value) == ValueKind.NONE
                    && !n.attr.startsWith("__")) {
                result.invalidOperations.add(n);
            }
            n.traverse(this);
            return null;
        }

        /** Load metadata without running a Java class initializer. */
        Class<?> loadClass(String name) {
            try {
                return Class.forName(name, false, StaticCodeAnalysis.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError | SecurityException ex) {
                return null;
            }
        }

        boolean unshadowed(String name) {
            for (Scope s = scope; s != null; s = s.parent) {
                if (s.declarations.names.contains(name) || s.declarations.globals.contains(name)) {
                    return false;
                }
            }
            return true;
        }

        /** Only infer a return type when every arity-compatible overload agrees.
         * Jython conversions are deliberately not approximated by Java assignability. */
        List<Method> candidates(Call call, List<Method> methods) {
            List<Method> matches = new ArrayList<>();
            for (Method m : methods) {
                Class<?>[] p = m.getParameterTypes();
                boolean special = p.length > 0 && p[0] == PyObject[].class;
                if (special || m.isVarArgs() || p.length == call.args.length) {
                    matches.add(m);
                }
            }
            return matches;
        }

        List<Method> methods(Class<?> type) {
            try {
                return Arrays.asList(methodCache.computeIfAbsent(type, Class::getMethods));
            } catch (LinkageError | SecurityException ex) {
                return null;
            }
        }

        List<Method> callMethods(Call call) {
            if (call.func instanceof Name) {
                String name = ((Name) call.func).id;
                return unshadowed(name) ? javaFunctions.get(name) : null;
            }
            if (!(call.func instanceof Attribute)) return null;
            Attribute attr = (Attribute) call.func;
            JavaValue receiver = javaValue(attr.value);
            if (receiver == null) return null;
            List<Method> all = methods(receiver.type);
            if (all == null) return null;
            List<Method> matching = new ArrayList<>();
            for (Method m : all) {
                if (m.getName().equals(attr.attr)
                        && (!receiver.classReference || Modifier.isStatic(m.getModifiers()))) {
                    matching.add(m);
                }
            }
            return matching;
        }

        boolean simpleCall(Call call) {
            return call.starargs == null && call.kwargs == null && call.keywords.length == 0;
        }

        JavaValue javaValue(exprType expression) {
            if (flow.dynamic || complexDepth != 0 || !flow.reachable) return null;
            if (expression instanceof Name) return flow.javaValues.get(((Name) expression).id);
            if (expression instanceof Attribute) {
                Attribute a = (Attribute) expression;
                JavaValue receiver = javaValue(a.value);
                if (receiver == null) return null;
                try {
                    Field field = receiver.type.getField(a.attr);
                    if (!receiver.classReference || Modifier.isStatic(field.getModifiers())) {
                        return instanceType(field.getType());
                    }
                } catch (NoSuchFieldException | LinkageError | SecurityException ex) {
                    // A JavaBean property may expose a getter instead of a field.
                }
                if (!receiver.classReference) {
                    try {
                        for (PropertyDescriptor property : Introspector.getBeanInfo(receiver.type).getPropertyDescriptors()) {
                            if (property.getName().equals(a.attr) && property.getReadMethod() != null) {
                                return instanceType(property.getPropertyType());
                            }
                        }
                    } catch (Exception | LinkageError ex) {
                        return null;
                    }
                }
                return null;
            }
            if (!(expression instanceof Call)) return null;
            Call call = (Call) expression;
            if (!simpleCall(call)) return null;
            JavaValue constructor = javaValue(call.func);
            if (constructor != null && constructor.classReference) {
                return instanceType(constructor.type);
            }
            List<Method> methods = callMethods(call);
            if (methods == null) return null;
            Class<?> type = null;
            for (Method method : candidates(call, methods)) {
                if (type != null && type != method.getReturnType()) return null;
                type = method.getReturnType();
            }
            return instanceType(type);
        }

        JavaValue instanceType(Class<?> type) {
            // Primitive and Python wrapper results have Python rather than Java semantics.
            if (type == null || type.isPrimitive() || type == Object.class
                    || type == String.class || PyObject.class.isAssignableFrom(type)
                    || type.isArray() || Number.class.isAssignableFrom(type)
                    || type == Boolean.class || type == Character.class) return null;
            return new JavaValue(type, false);
        }

        /** Missing members on a declared interface are advisory: a runtime subtype
         * may supply them. Do not diagnose Python special methods or bean callables. */
        void checkJavaCall(Call call) {
            if (flow.dynamic || complexDepth != 0 || !flow.reachable || !simpleCall(call)) return;
            if (call.func instanceof Attribute) {
                Attribute a = (Attribute) call.func;
                if (a.attr.startsWith("__")) return;
                JavaValue receiver = javaValue(a.value);
                if (receiver == null || javaValue(a) != null) return;
                List<Method> methods = callMethods(call);
                if (methods == null) return;
                if (methods.isEmpty()) {
                    // Public fields and bean properties can contain Python callables.
                    try {
                        receiver.type.getField(a.attr);
                        return;
                    } catch (NoSuchFieldException ex) {
                        // Continue with the bean check.
                    } catch (LinkageError | SecurityException ex) { return; }
                    try {
                        for (PropertyDescriptor p : Introspector.getBeanInfo(receiver.type).getPropertyDescriptors()) {
                            if (p.getName().equals(a.attr)) return;
                        }
                    } catch (Exception | LinkageError ex) { return; }
                    result.javaDiagnostics.add(new JavaDiagnostic(call,
                            "Method " + a.attr + " is not declared on " + receiver.type.getName()));
                } else if (candidates(call, methods).isEmpty()) {
                    result.javaDiagnostics.add(new JavaDiagnostic(call,
                            "No declared overload of " + receiver.type.getName() + "." + a.attr
                            + " accepts " + call.args.length + " positional arguments"));
                }
            }
        }

        /** A signature is usable only when the same definition reaches this call. */
        FunctionDef signature(exprType expression) {
            if (flow.dynamic || complexDepth != 0 || !(expression instanceof Name)) {
                return null;
            }
            return flow.signatures.get(((Name) expression).id);
        }

        /** Match positional and named arguments; expanded arguments are unknown. */
        boolean invalidArguments(Call call, argumentsType parameters) {
            if (call.starargs != null || call.kwargs != null) {
                return false;
            }
            int count = parameters.args.length;
            if (call.args.length > count && parameters.vararg == null) {
                return true;
            }
            boolean[] supplied = new boolean[count];
            Arrays.fill(supplied, 0, Math.min(count, call.args.length), true);
            Set<String> keywords = new HashSet<>();
            for (keywordType keyword : call.keywords) {
                if (!keywords.add(keyword.arg)) {
                    return true;
                }
                int index = -1;
                for (int i = 0; i < count; i++) {
                    if (parameters.args[i] instanceof Name
                            && keyword.arg.equals(((Name) parameters.args[i]).id)) {
                        index = i;
                        break;
                    }
                }
                if (index < 0) {
                    if (parameters.kwarg == null) {
                        return true;
                    }
                } else {
                    if (supplied[index]) {
                        return true;
                    }
                    supplied[index] = true;
                }
            }
            for (int i = 0; i < count - parameters.defaults.length; i++) {
                if (!supplied[i]) {
                    return true;
                }
            }
            return false;
        }

        Integer literalLength(exprType expression) {
            if (expression instanceof Tuple) {
                return ((Tuple) expression).elts.length;
            }
            if (expression instanceof org.python.parser.ast.List) {
                return ((org.python.parser.ast.List) expression).elts.length;
            }
            return null;
        }

        /** Initially infer return arity only for a final, straight-line return.
         * Earlier control flow could return a different value or fall through. */
        Integer tupleLength(exprType expression) {
            Integer length = literalLength(expression);
            if (length != null || !(expression instanceof Call)) {
                return length;
            }
            FunctionDef definition = signature(((Call) expression).func);
            if (definition == null || definition.body.length == 0) {
                return null;
            }
            for (int i = 0; i < definition.body.length - 1; i++) {
                stmtType statement = definition.body[i];
                if (!(statement instanceof Assign || statement instanceof Expr
                        || statement instanceof Pass)) {
                    return null;
                }
            }
            stmtType last = definition.body[definition.body.length - 1];
            return last instanceof Return ? literalLength(((Return) last).value) : null;
        }

        @Override
        public Object visitExpr(Expr n) throws Exception {
            if (flow.reachable && n.value instanceof Compare) {
                result.discardedComparisons.add(n.value);
            }
            walk(n.value);
            return null;
        }

        /** Compare only literal string and integer keys, never evaluate expressions. */
        @Override
        public Object visitDict(Dict n) throws Exception {
            Set<Object> keys = new HashSet<>();
            for (exprType key : n.keys) {
                Object value = key instanceof Str ? ((Str) key).s : integerLiteral(key);
                if (flow.reachable && value != null && !keys.add(value)) {
                    result.duplicateKeys.add(key);
                }
            }
            n.traverse(this);
            return null;
        }

        /** Report the first statement of each unreachable tail. Loop exits are
         * handled separately because the current flow model has no break edges. */
        @Override
        void walk(SimpleNode[] nodes) throws Exception {
            if (nodes == null) {
                return;
            }
            for (SimpleNode node : nodes) {
                if (!flow.reachable && node instanceof stmtType) {
                    result.unreachable.add(node);
                    break;
                }
                walk(node);
                if (node instanceof Break || node instanceof Continue) {
                    // Do not propagate a loop-local exit beyond this statement list.
                    int index = Arrays.asList(nodes).indexOf(node);
                    if (index + 1 < nodes.length) {
                        result.unreachable.add(nodes[index + 1]);
                    }
                    break;
                }
            }
        }

        Flow branch(Flow start, stmtType[] body) throws Exception {
            flow = start.copy();
            walk(body);
            return flow;
        }
        @Override
        public Object visitIf(If n) throws Exception {
            walk(n.test);
            Flow start = flow.copy();
            Flow a = branch(start, n.body);
            Flow b = branch(start, n.orelse);
            flow = Flow.merge(a,b);
            return null;
        }
        /** Return a small integer literal without evaluating any Python code. */
        Long integerLiteral(exprType expression) {
            if (expression instanceof Num) {
                Object value = ((Num) expression).n;
                if (value instanceof PyInteger) return (long) ((PyInteger) value).getValue();
                if (value instanceof Integer) return ((Integer) value).longValue();
            }
            if (expression instanceof UnaryOp) {
                UnaryOp unary = (UnaryOp) expression;
                Long value = integerLiteral(unary.operand);
                if (value != null && unary.op == UnaryOp.USub) return -value;
                if (value != null && unary.op == UnaryOp.UAdd) return value;
            }
            return null;
        }

        /** Prove nonemptiness only for literals and unshadowed standard range calls. */
        boolean nonempty(exprType expression) {
            if (expression instanceof Tuple) return ((Tuple) expression).elts.length > 0;
            if (expression instanceof org.python.parser.ast.List)
                return ((org.python.parser.ast.List) expression).elts.length > 0;
            if (expression instanceof Str) return !((Str) expression).s.isEmpty();
            if (!(expression instanceof Call) || flow.dynamic) return false;
            Call call = (Call) expression;
            if (!(call.func instanceof Name)) return false;
            String name = ((Name) call.func).id;
            if (!("range".equals(name) || "xrange".equals(name)) || !predefined.contains(name)) return false;
            for (Scope s = scope; s != null; s = s.parent) {
                if (s.declarations.names.contains(name) || s.declarations.globals.contains(name)) return false;
            }
            if (call.starargs != null || call.kwargs != null || call.keywords.length != 0
                    || call.args.length < 1 || call.args.length > 3) return false;
            Long first = integerLiteral(call.args[0]);
            Long stop = call.args.length == 1 ? first : integerLiteral(call.args[1]);
            Long start = call.args.length == 1 ? Long.valueOf(0) : first;
            Long step = call.args.length == 3 ? integerLiteral(call.args[2]) : Long.valueOf(1);
            return start != null && stop != null && step != null
                    && (step > 0 && start < stop || step < 0 && start > stop);
        }

        /** Early exits can bypass assignments. Be conservative until a full CFG exists. */
        boolean hasEarlyExit(stmtType[] body) throws Exception {
            final boolean[] found = {false};
            new Walker() {
                @Override
                public Object visitBreak(Break n) {
                    found[0] = true;
                    return null;
                }
                @Override
                public Object visitContinue(Continue n) {
                    found[0] = true;
                    return null;
                }
                @Override
                public Object visitReturn(Return n) {
                    found[0] = true;
                    return null;
                }
                @Override
                public Object visitRaise(Raise n) {
                    found[0] = true;
                    return null;
                }
                @Override
                public Object visitFunctionDef(FunctionDef n) {
                    return null;
                }
                @Override
                public Object visitClassDef(ClassDef n) {
                    return null;
                }
            }.walk(body);
            return found[0];
        }

        @Override

        public Object visitFor(For n) throws Exception {
            walk(n.iter);
            Flow start = flow.copy();
            boolean guaranteed = nonempty(n.iter) && !hasEarlyExit(n.body);
            protectReaching();
            complexDepth++;
            target(n.target, false);
            walk(n.body);
            complexDepth--;
            // Unknown iterators may be empty; proven nonempty iterators need no zero-trip path.
            if (!guaranteed) flow = Flow.merge(start, flow);
            flow.signatures.clear();
            flow.javaValues.clear();
            flow.kinds.clear(); // Loop-carried types are not yet solved to a fixed point.
            walk(n.orelse);
            return null;
        }
        @Override
        public Object visitWhile(While n) throws Exception {
            walk(n.test);
            Flow start = flow.copy();
            protectReaching();
            complexDepth++;
            walk(n.body);
            complexDepth--;
            flow = Flow.merge(start, flow);
            flow.signatures.clear();
            flow.javaValues.clear();
            flow.kinds.clear();
            walk(n.orelse);
            return null;
        }
        @Override
        public Object visitReturn(Return n) throws Exception {
            n.traverse(this);
            protectReaching();
            flow.reachable = false;
            return null;
        }
        @Override
        public Object visitRaise(Raise n) throws Exception {
            n.traverse(this);
            protectReaching();
            flow.reachable = false;
            return null;
        }
        @Override
        public Object visitTryExcept(TryExcept n) throws Exception {
            Flow start = flow.copy();
            protectReaching();
            complexDepth++;
            walk(n.body);
            walk(n.orelse);
            Flow merged = flow;
            for (excepthandlerType h : n.handlers) {
                flow = start.copy();
                flow.dynamic = true;
                // exception may occur anywhere in body
                walk(h.type);
                if (h.name != null) target(h.name, false);
                walk(h.body);
                flow.dynamic = start.dynamic;
                merged = Flow.merge(merged, flow);
            }
            flow = merged;
            complexDepth--;
            return null;
        }
        @Override
        public Object visitListComp(ListComp n) throws Exception {
            Flow start = flow.copy();
            protectReaching();
            complexDepth++;
            for (listcompType g : n.generators) {
                walk(g.iter);
                target(g.target, false);
                walk(g.ifs);
            }
            walk(n.elt);
            complexDepth--;
            flow = Flow.merge(start, flow);
            return null;
        }
        @Override
        public Object visitImport(Import n) {
            for (aliasType a : n.names) bind(imported(a,false), a, false);
            return null;
        }
        @Override
        public Object visitImportFrom(ImportFrom n) {
            if (n.names.length == 0) flow.dynamic = true;
            for (aliasType a : n.names) {
                if ("*".equals(a.name)) flow.dynamic = true;
                else {
                    String name = imported(a, true);
                    bind(name, a, false);
                    Class<?> type = loadClass(n.module + "." + a.name);
                    if (type != null) flow.javaValues.put(name, new JavaValue(type, true));
                }
            }
            return null;
        }
        @Override
        public Object visitExec(Exec n) throws Exception {
            protectReaching();
            n.traverse(this);
            flow.dynamic = true;
            return null;
        }
        // Avoid dead-store warnings where the current approximation cannot prove them.
        void protectReaching() {
            for (Set<SimpleNode> defs : flow.reaching.values()) scope.used.addAll(defs);
        }
        void finishScope() {
            protectReaching();
            if (flow.dynamic) scope.used.addAll(scope.overwritten);
        }
        /** Analyze a nested scope independently, then restore the enclosing flow. */
        void nested(argumentsType args, stmtType[] body, exprType expression, boolean function) throws Exception {
            Scope old = scope;
            Flow saved = flow;
            Declarations d = new Declarations();
            d.walk(body);
            d.walk(expression);
            if (args != null) {
                d.walk(args.args);
                if (args.vararg != null) d.names.add(args.vararg);
                if (args.kwarg != null) d.names.add(args.kwarg);
            }
            d.names.removeAll(d.globals);
            scope = new Scope(old, d, function);
            scopes.add(scope);
            flow = new Flow();
            if (args != null) {
                for (exprType a : args.args) target(a, false);
                if (args.vararg != null) bind(args.vararg,null,false);
                if (args.kwarg != null) bind(args.kwarg,null,false);
                scope.writes.clear();
                // unused callback parameters are not warnings
            }
            walk(body);
            walk(expression);
            finishScope();
            scope = old;
            flow = saved;
        }
        @Override
        public Object visitFunctionDef(FunctionDef n) throws Exception {
            walk(n.args.defaults);
            bind(n.name,null,false);
            flow.kinds.put(n.name, ValueKind.FUNCTION);
            flow.signatures.put(n.name, n);
            nested(n.args,n.body,null,true);
            return null;
        }
        @Override
        public Object visitLambda(Lambda n) throws Exception {
            walk(n.args.defaults);
            nested(n.args,null,n.body,true);
            return null;
        }
        @Override
        public Object visitClassDef(ClassDef n) throws Exception {
            walk(n.bases);
            nested(null,n.body,null,false);
            bind(n.name,null,false);
            return null;
        }
        AnalysisResult run(Module module) throws Exception {
            Declarations d = new Declarations();
            d.walk(module.body);
            scope = new Scope(null,d,false);
            scopes.add(scope);
            walk(module.body);
            finishScope();
            for (Scope s : scopes) for (Map.Entry<String,Set<SimpleNode>> e : s.writes.entrySet()) {
                if (!s.reads.contains(e.getKey()) && !"result".equals(e.getKey()) && !e.getKey().startsWith("_"))
                    result.unused.addAll(e.getValue());
                else if (!s.external.contains(e.getKey()) && !"result".equals(e.getKey()) && !e.getKey().startsWith("_")) {
                    for (SimpleNode node : e.getValue())
                        if (s.overwritten.contains(node) && !s.used.contains(node)) result.unused.add(node);
                }
            }
            return result;
        }
    }

    private static Set<String> names(boolean appContext, String pwd) {
        PySystemState.initialize();
        Set<String> names = new HashSet<>();
        PyObject keys = PySystemState.builtins.invoke("keys");
        for (int i=0; i<keys.__len__(); i++) names.add(keys.__getitem__(i).toString());
        if (appContext) names.addAll(AppNames.NAMES);
        if (pwd != null) names.add("PWD");
        return names;
    }
    private static class AppNames {
        static final Set<String> FUNCTIONS = new HashSet<>();
        static final Map<String, List<Method>> JAVA_FUNCTIONS = new HashMap<>();
        static final Set<String> NAMES = load();
        static Set<String> load() {
            Set<String> names = new HashSet<>(Arrays.asList("dom","monitor","plotx","plot","dataset","annotation"));
            try {
                InteractiveInterpreter interp = JythonUtil.createInterpreter(true);
                if (Util.isLegacyImports()) {
                    try (InputStream in = JythonUtil.class.getResourceAsStream("/appContextImports2025.py")) {
                        if (in != null) interp.execfile(in,"/appContextImports2025.py");
                    }
                }
                PyObject keys = interp.getLocals().invoke("keys");
                for (int i = 0; i < keys.__len__(); i++) {
                    PyObject key = keys.__getitem__(i);
                    names.add(key.toString());
                    PyObject value = interp.getLocals().__finditem__(key);
                    if (value instanceof PyFunction || value instanceof PyBuiltinFunction
                            || value instanceof PyReflectedFunction) {
                        FUNCTIONS.add(key.toString());
                        if (value instanceof PyReflectedFunction) {
                            List<Method> methods = reflectedMethods((PyReflectedFunction) value);
                            if (!methods.isEmpty()) JAVA_FUNCTIONS.put(key.toString(), methods);
                        }
                    }
                }
            }  catch (Exception ex) {
                throw new IllegalStateException("Cannot initialize Autoplot symbols",ex);
            }
            return names;
        }
    }
    /** Jython 2.2 exposes overload entries through a package-private class.
     * If metadata is inaccessible, leave the function's return type unknown. */
    private static List<Method> reflectedMethods(PyReflectedFunction function) {
        List<Method> methods = new ArrayList<>();
        try {
            Object entries = function.argslist;
            for (int i = 0; i < function.nargs; i++) {
                Object entry = Array.get(entries, i);
                Field data = entry.getClass().getField("data");
                data.setAccessible(true);
                Object value = data.get(entry);
                if (!(value instanceof Method) || !Modifier.isStatic(((Method) value).getModifiers())) {
                    return Collections.emptyList();
                }
                methods.add((Method) value);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            return Collections.emptyList();
        }
        return methods;
    }

    public static AnalysisResult analyze(String script, boolean appContext, String pwd) {
        return analyze(script, names(appContext, pwd), functionNames(appContext),
                appContext ? AppNames.JAVA_FUNCTIONS : Collections.emptyMap());
    }

    public static AnalysisResult analyze(String script, Set<String> predefined) {
        return analyze(script, predefined, new HashSet<>(Arrays.asList("zeros", "range", "xrange", "plot")));
    }

    /** Explicit function inventory for callers that supply their own namespace. */
    public static AnalysisResult analyze(String script, Set<String> predefined, Set<String> functions) {
        return analyze(script, predefined, functions, Collections.emptyMap());
    }

    public static AnalysisResult analyze(String script, Set<String> predefined,
            Set<String> functions, Map<String, List<Method>> javaFunctions) {
        Module module = (Module) org.python.core.parser.parse(script,"exec");
        try {
            return new Analyzer(predefined, functions, javaFunctions).run(module);
        }
        catch (Exception ex) {
            throw new IllegalStateException("Static analysis failed",ex);
        }
    }
    private static Set<String> functionNames(boolean appContext) {
        Set<String> functions = new HashSet<>();
        PyObject keys = PySystemState.builtins.invoke("keys");
        for (int i = 0; i < keys.__len__(); i++) {
            PyObject key = keys.__getitem__(i);
            if (PySystemState.builtins.__finditem__(key) instanceof PyBuiltinFunction) {
                functions.add(key.toString());
            }
        }
        if (appContext) functions.addAll(AppNames.FUNCTIONS);
        return functions;
    }

    public static List<SimpleNode> showReadButNotAssigned(String script, boolean appContext, String pwd) {
        return analyze(script,names(appContext,pwd),functionNames(appContext)).undefined;
    }
    public static List<SimpleNode> showReassignFunctionCall(String script, boolean appContext, String pwd) {
        AnalysisResult result = analyze(script, appContext, pwd);
        // The legacy editor has no separate invalid-operation channel.
        List<SimpleNode> nodes = new ArrayList<>(result.nonCallable);
        nodes.addAll(result.invalidOperations);
        nodes.addAll(result.discardedComparisons);
        nodes.addAll(result.duplicateKeys);
        nodes.addAll(result.unreachable);
        nodes.addAll(result.argumentErrors);
        nodes.addAll(result.unpackingErrors);
        for (JavaDiagnostic diagnostic : result.javaDiagnostics) nodes.add(diagnostic.node);
        return nodes;
    }
    public static List<SimpleNode> showWriteWithoutRead(String script) {
        return analyze(script,names(true,null),functionNames(true)).unused;
    }
    public static List<SimpleNode> showUsage(String script, final String symbol) {
        final List<SimpleNode> found = new ArrayList<>();
        Module module = (Module) org.python.core.parser.parse(script,"exec");
        try {
            new Walker() {
                @Override
                public Object visitName(Name n) {
                    if (symbol.equals(n.id)) found.add(n);
                    return null;
                }
            }.walk(module);
        }  catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        return found;
    }
}
