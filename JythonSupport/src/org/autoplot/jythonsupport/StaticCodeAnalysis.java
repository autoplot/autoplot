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
    private static final String VERSION = "0.9.2";

    /** Return the static analyzer release identifier. */
    public static String getVersion() { return VERSION; }
    /** Select the implicit symbols available to the script. */
    public enum ScriptContext { APPLICATION, DATA_SOURCE }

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
        final Map<String, List<String>> allowedStrings = new HashMap<>();
        final Set<String> nonCallable = new HashSet<>();
        final Map<String, JavaValue> javaValues = new HashMap<>();
        final Map<String, Class<?>> importedReturns = new HashMap<>();
        final Map<String, Map<String, JavaValue>> dictionaryEntries = new HashMap<>();
        final Map<String, ValueKind> kinds = new HashMap<>();
        final Map<String, FunctionDef> signatures = new HashMap<>();
        final Map<String, Set<SimpleNode>> reaching = new HashMap<>();
        boolean dynamic;
        boolean externalNamespace;
        boolean reachable = true;
        Flow copy() {
            Flow f = new Flow();
            f.defined.addAll(defined);
            f.allowedStrings.putAll(allowedStrings);
            f.nonCallable.addAll(nonCallable);
            f.kinds.putAll(kinds);
            f.javaValues.putAll(javaValues);
            f.importedReturns.putAll(importedReturns);
            for (Map.Entry<String, Map<String, JavaValue>> e : dictionaryEntries.entrySet())
                f.dictionaryEntries.put(e.getKey(), new HashMap<>(e.getValue()));
            f.signatures.putAll(signatures);
            for (Map.Entry<String, Set<SimpleNode>> e : reaching.entrySet())
                f.reaching.put(e.getKey(), new HashSet<>(e.getValue()));
            f.dynamic = dynamic;
            f.externalNamespace = externalNamespace;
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
            f.allowedStrings.entrySet().removeIf(e -> !e.getValue().equals(b.allowedStrings.get(e.getKey())));
            for (Map.Entry<String, Set<SimpleNode>> e : b.reaching.entrySet())
                f.reaching.computeIfAbsent(e.getKey(), k -> new HashSet<>()).addAll(e.getValue());
            f.nonCallable.retainAll(b.nonCallable);
            f.importedReturns.entrySet().removeIf(e -> e.getValue() != b.importedReturns.get(e.getKey()));
            f.javaValues.entrySet().removeIf(e -> !e.getValue().equals(b.javaValues.get(e.getKey())));
            f.dictionaryEntries.entrySet().removeIf(e -> !e.getValue().equals(b.dictionaryEntries.get(e.getKey())));
            f.kinds.entrySet().removeIf(e -> b.kinds.get(e.getKey()) != e.getValue());
            f.signatures.entrySet().removeIf(e -> b.signatures.get(e.getKey()) != e.getValue());
            f.dynamic |= b.dynamic;
            f.externalNamespace |= b.externalNamespace;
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

    /** Diagnostic categories for a single analysis. Lists are mutable and initially empty. */
    public static final class AnalysisResult {
        public final List<JavaDiagnostic> javaDiagnostics = new ArrayList<>();
        /** Invalid indexing, item assignment, or attribute access on known values. */
        public final List<SimpleNode> discardedComparisons = new ArrayList<>();
        public final List<SimpleNode> duplicateKeys = new ArrayList<>();
        public final List<SimpleNode> unreachable = new ArrayList<>();
        public final List<SimpleNode> argumentErrors = new ArrayList<>();
        public final List<SimpleNode> unpackingErrors = new ArrayList<>();
        public final List<SimpleNode> invalidOperations = new ArrayList<>();
        public final List<SimpleNode> possiblyUndefined = new ArrayList<>();
        public final List<JavaDiagnostic> typeChanges = new ArrayList<>();
        public final List<SimpleNode> undefined = new ArrayList<>();
        public final List<SimpleNode> unused = new ArrayList<>();
        public final List<SimpleNode> nonCallable = new ArrayList<>();
    }

    private static class Analyzer extends Walker {
        final AnalysisResult result = new AnalysisResult();
        final Set<String> globalWrites = new HashSet<>();
        final Set<String> predefined;
        final Set<String> functions;
        final Map<String, List<Method>> javaFunctions;
        final Map<String, JavaValue> initialTypes = new HashMap<>();
        final Map<String, Class<?>> returnHints = new HashMap<>();
        ScriptContext context = ScriptContext.APPLICATION;
        // Completion-only call-site evidence, keyed by AST definition identity.
        boolean collectCalls;
        boolean collectNestedCalls;
        List<Class<?>> overrideBases = Collections.emptyList();
        final Map<FunctionDef, JavaValue[]> callTypes = new IdentityHashMap<>();
        final Map<FunctionDef, JavaValue[]> seedTypes = new IdentityHashMap<>();
        exprType query;
        boolean queryLocalNames;
        boolean queryOverrides;
        List<String> overrideSuggestions = Collections.emptyList();
        ClassDef currentClass;
        String instanceParameter;
        final Map<ClassDef, Map<String, JavaValue>> instanceFields = new IdentityHashMap<>();
        final Map<String, Class<?>> instanceMembers = new TreeMap<>();
        boolean isInstanceReceiver(exprType expression) {
            return currentClass != null && instanceParameter != null && expression instanceof Name
                    && instanceParameter.equals(((Name) expression).id);
        }

        final Map<String, Class<?>> localNames = new TreeMap<>();
        int queryLine, queryColumn;
        Class<?> queryResult;
        boolean queryClassReference;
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
            if (s != scope) known |= s.declarations.names.contains(n.id)
                    || (s.parent == null && globalWrites.contains(n.id));
            if (!known && !flow.dynamic && !flow.externalNamespace && flow.reachable) {
                if (defs != null && !defs.isEmpty()) result.possiblyUndefined.add(n);
                else result.undefined.add(n);
            }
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
            flow.allowedStrings.remove(name);
            flow.kinds.remove(name);
            flow.javaValues.remove(name);
            flow.importedReturns.remove(name);
            flow.dictionaryEntries.remove(name);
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
                flow.allowedStrings.remove(n.id);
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
            List<String> allowed = allowedStrings(n.value);
            ValueKind kind = kindOf(n.value);
            JavaValue javaValue = javaValue(n.value);
            // Do not track entries through aliases or escaping containers.
                if (n.value instanceof Name || n.value instanceof Attribute
                        || n.value instanceof Tuple || n.value instanceof org.python.parser.ast.List)
                    flow.dictionaryEntries.clear();
            for (exprType t : n.targets) {
                if (t instanceof Name && javaValue != null) {
                    Name name = (Name) t;
                    JavaValue old = flow.javaValues.get(name.id);
                    if (old != null && !old.classReference && !javaValue.classReference
                            && !old.type.isAssignableFrom(javaValue.type)
                            && !javaValue.type.isAssignableFrom(old.type)
                            && !(numeric(old.type) && numeric(javaValue.type))
                            && !references(n.value, name.id)) {
                        result.typeChanges.add(new JavaDiagnostic(name, "Variable '" + name.id
                                + "' changes type from " + old.type.getSimpleName()
                                + " to " + javaValue.type.getSimpleName()));
                    }
                }
                if (collectCalls && t instanceof Attribute && isInstanceReceiver(((Attribute) t).value)) {
                    Map<String, JavaValue> fields = instanceFields.computeIfAbsent(currentClass, k -> new TreeMap<>());
                    String name = ((Attribute) t).attr;
                    if (!fields.containsKey(name)) fields.put(name, javaValue);
                    else if (!Objects.equals(fields.get(name), javaValue)) fields.put(name, null);
                }
                target(t, false);
                if (t instanceof Name && allowed != null) {
                    flow.allowedStrings.put(((Name) t).id, allowed);
                }
                    if (t instanceof Subscript) {
                        Subscript sub = (Subscript)t;
                        String key = stringIndex(sub);
                        if (sub.value instanceof Name && key != null) {
                            String owner = ((Name)sub.value).id;
                            Map<String, JavaValue> entries = flow.dictionaryEntries.get(owner);
                            if (entries != null) {
                                if (javaValue == null) entries.remove(key);
                                else entries.put(key, javaValue);
                            }
                        } else flow.dictionaryEntries.clear();
                    }
                if (t instanceof Name && javaValue != null) {
                    flow.javaValues.put(((Name) t).id, javaValue);
                        if (javaValue.type == PyDictionary.class && n.targets.length == 1
                                && (n.value instanceof Dict || (n.value instanceof Call
                                        && ((Call)n.value).func instanceof Name
                                        && "dict".equals(((Name)((Call)n.value).func).id)))) {
                            Map<String, JavaValue> entries = new HashMap<>();
                            if (n.value instanceof Dict) {
                                Dict d = (Dict)n.value;
                                for (int i = 0; i < d.keys.length; i++) {
                                    if (d.keys[i] instanceof Str) {
                                        String key = ((Str)d.keys[i]).s;
                                        JavaValue v = javaValue(d.values[i]);
                                        if (v != null) entries.put(key, v);
                                        else entries.remove(key);
                                    } else entries.clear();
                                }
                            }
                            flow.dictionaryEntries.put(((Name)t).id, entries);
                        }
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
                flow.dictionaryEntries.clear();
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

        String enumMarker;
        List<String> enumMatches = Collections.emptyList();
        int enumPrefixLength;
        int enumSuffixLength;
        boolean enumReplaceWhole;

        /** Read literal string enumerations only; never evaluate constraints. */
        List<String> allowedStrings(exprType expression) {
            if (flow.dynamic || flow.externalNamespace) return null;
            if (expression instanceof Name) {
                String name = ((Name) expression).id;
                return globalWrites.contains(name) ? null : flow.allowedStrings.get(name);
            }
            if (!(expression instanceof Call)) return null;
            Call call = (Call) expression;
            if (!(call.func instanceof Name) || !"getParam".equals(((Name) call.func).id)
                    || !unshadowed("getParam") || !simpleCall(call) || call.args.length != 4
                    || !(call.args[1] instanceof Str)) return null;
            exprType constraint = call.args[3];
            if (constraint instanceof Dict) {
                Dict dict = (Dict) constraint;
                constraint = null;
                for (int i = 0; i < dict.keys.length; i++) {
                    if (!(dict.keys[i] instanceof Str)) return null;
                    if ("format".equals(((Str) dict.keys[i]).s)) return null;
                    if ("values".equals(((Str) dict.keys[i]).s)) {
                        if (constraint != null) return null;
                        constraint = dict.values[i];
                    }
                }
            }
            if (!(constraint instanceof org.python.parser.ast.List)) return null;
            List<String> values = new ArrayList<>();
            for (exprType item : ((org.python.parser.ast.List) constraint).elts) {
                if (!(item instanceof Str)) return null;
                String value = ((Str) item).s;
                if (!values.contains(value)) values.add(value);
            }
            return values.isEmpty() ? null : values;
        }

        void checkAllowed(exprType literal, List<String> values) {
            if (values == null || !(literal instanceof Str) || !flow.reachable) return;
            String value = ((Str) literal).s;
            if (enumMarker != null) {
                int marker = value.indexOf(enumMarker);
                if (marker >= 0 && (enumReplaceWhole || marker + enumMarker.length() == value.length())) {
                    String prefix = value.substring(0, marker);
                    enumPrefixLength = prefix.length();
                    enumSuffixLength = value.length() - marker - enumMarker.length();
                    enumMatches = new ArrayList<>();
                    for (String option : values) {
                        if (enumReplaceWhole || option.startsWith(prefix)) enumMatches.add(option);
                    }
                    throw new QueryComplete();
                }
                return;
            }
            if (!values.contains(value) && complexDepth == 0 && !collectCalls) {
                result.javaDiagnostics.add(new JavaDiagnostic(literal,
                        "Value '" + value + "' is not in getParam allowed values " + values));
            }
        }

        @Override
        public Object visitCompare(Compare n) throws Exception {
            exprType left = n.left;
            for (int i = 0; i < n.comparators.length; i++) {
                exprType right = n.comparators[i];
                if (n.ops[i] == Compare.Eq || n.ops[i] == Compare.NotEq) {
                    checkAllowed(right, allowedStrings(left));
                    checkAllowed(left, allowedStrings(right));
                }
                left = right;
            }
            n.traverse(this);
            return null;
        }

        void checkConstraintKeys(Call call) {
            if (enumMarker == null || !enumReplaceWhole || flow.dynamic || flow.externalNamespace
                    || !(call.func instanceof Name) || !"getParam".equals(((Name) call.func).id)
                    || !unshadowed("getParam") || !simpleCall(call) || call.args.length != 4
                    || !(call.args[3] instanceof Dict)) return;
            Dict dict = (Dict) call.args[3];
            for (exprType key : dict.keys) {
                if (!(key instanceof Str)) continue;
                String value = ((Str) key).s;
                int marker = value.indexOf(enumMarker);
                if (marker < 0) continue;
                List<String> choices = new ArrayList<>(Arrays.asList("min", "max", "values", "examples", "labels", "regex", "glob", "format"));
                if (call.args[0] instanceof Str && "timerange".equals(((Str) call.args[0]).s)) {
                    choices.add("minWidth");
                    choices.add("maxWidth");
                }
                for (exprType other : dict.keys) {
                    if (other != key && other instanceof Str) choices.remove(((Str) other).s);
                }
                checkAllowed(key, choices);
            }
        }

        @Override
        public Object visitCall(Call n) throws Exception {
            checkConstraintKeys(n);
            List<String> allowed = allowedStrings(n);
            if (allowed != null) checkAllowed(n.args[1], allowed);
                if (collectCalls && (!scope.function || collectNestedCalls) && !flow.dynamic && flow.reachable
                        && n.func instanceof Name) {
                    FunctionDef def = flow.signatures.get(((Name) n.func).id);
                    if (def != null) {
                        JavaValue[] types = new JavaValue[def.args.args.length];
                        if (n.starargs == null && n.kwargs == null && !invalidArguments(n, def.args)) {
                            for (int i = 0; i < Math.min(types.length, n.args.length); i++)
                                types[i] = javaValue(n.args[i]);
                            for (keywordType kw : n.keywords)
                                for (int i = 0; i < types.length; i++)
                                    if (def.args.args[i] instanceof Name && kw.arg.equals(((Name) def.args.args[i]).id))
                                        types[i] = javaValue(kw.value);
                        }
                        JavaValue[] previous = callTypes.get(def);
                        if (previous == null) callTypes.put(def, types);
                        else for (int i = 0; i < types.length; i++)
                            if (!Objects.equals(previous[i], types[i])) previous[i] = null;
                    }
                }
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
                flow.dictionaryEntries.clear(); // calls may mutate or retain aliases
            if (n.func instanceof Name && "execfile".equals(((Name) n.func).id)
                    && unshadowed("execfile")) flow.externalNamespace = true;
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
                if (n.ctx == Name.Del) flow.dictionaryEntries.clear();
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

        boolean references(exprType expression, String name) throws Exception {
            final boolean[] found = {false};
            new Walker() {
                @Override public Object visitName(Name n) {
                    if (n.ctx == Name.Load && name.equals(n.id)) found[0] = true;
                    return null;
                }
            }.walk(expression);
            return found[0];
        }

        boolean numeric(Class<?> t) {
            return Number.class.isAssignableFrom(t) || t == int.class || t == long.class
                    || t == double.class || t == float.class || t == short.class || t == byte.class;
        }

        /** Prefer direct Java matches for known arguments; leave unknown conversions ambiguous. */
        List<Method> returnCandidates(Call call, List<Method> methods) {
            List<Method> arity = candidates(call, methods);
            List<Method> best = new ArrayList<>();
            int bestScore = Integer.MAX_VALUE;
            for (Method method : arity) {
                Class<?>[] params = method.getParameterTypes();
                if (explicitReceiver(call, method) || method.isVarArgs() || (params.length > 0 && params[0] == PyObject[].class)) return arity;
                int score = 0;
                for (int i = 0; i < params.length; i++) {
                    JavaValue arg = javaValue(call.args[i]);
                    if (arg == null || arg.classReference) return arity;
                    Class<?> a = arg.type, p = params[i];
                    if (a == p) continue;
                    if (p.isAssignableFrom(a) && p != Object.class) score += 1;
                    else if (numeric(a) && numeric(p)) score += 2;
                    else if (p == Object.class) score += 3;
                    else score += 10;
                }
                if (score < bestScore) { best.clear(); bestScore = score; }
                if (score == bestScore) best.add(method);
            }
            return bestScore >= 10 ? arity : best;
        }

        /** Only infer a return type when every arity-compatible overload agrees.
         * Jython conversions are deliberately not approximated by Java assignability. */
        /** Jython permits Class.instanceMethod(instance, arguments). */
        boolean explicitReceiver(Call call, Method method) {
            if (Modifier.isStatic(method.getModifiers()) || !(call.func instanceof Attribute)) return false;
            JavaValue receiver = javaValue(((Attribute) call.func).value);
            return receiver != null && receiver.classReference;
        }

        List<Method> candidates(Call call, List<Method> methods) {
            List<Method> matches = new ArrayList<>();
            for (Method m : methods) {
                Class<?>[] p = m.getParameterTypes();
                int argc = call.args.length - (explicitReceiver(call, m) ? 1 : 0);
                boolean special = p.length > 0 && p[0] == PyObject[].class;
                if (special || (m.isVarArgs() ? argc >= p.length - 1 : p.length == argc)) {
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
            if (all != null && !receiver.classReference) {
                all = new ArrayList<>(all);
                if (receiver.type.isInterface()) all.addAll(Arrays.asList(Object.class.getMethods()));
                for (Class<?> subtype : compatibleSubtypes(receiver.type)) {
                    List<Method> extra = methods(subtype);
                    if (extra != null) all.addAll(extra);
                }
            }
            if (all == null) return null;
            List<Method> matching = new ArrayList<>();
            for (Method m : all) {
                if (m.getName().equals(attr.attr)
                        && (!receiver.classReference || Modifier.isStatic(m.getModifiers()) || call.args.length > 0)) {
                    matching.add(m);
                }
            }
            return matching;
        }

        boolean simpleCall(Call call) {
            return call.starargs == null && call.kwargs == null && call.keywords.length == 0;
        }

        String stringIndex(Subscript sub) {
            if (sub.slice instanceof Index && ((Index)sub.slice).value instanceof Str)
                return ((Str)((Index)sub.slice).value).s;
            return null;
        }

        Class<?> mathReturnType(String name) {
            Class<?> module = loadClass("org.python.modules.math");
            if (module == null) return null;
            Class<?> result = null;
            for (Method m : module.getMethods()) {
                if (!m.getName().equals(name) || !Modifier.isStatic(m.getModifiers())) continue;
                if (result != null && result != m.getReturnType()) return null;
                result = m.getReturnType();
            }
            return result;
        }

        boolean completionInference() {
            return query != null || queryLocalNames || collectCalls;
        }

        /** Semantic contracts for QDataSet properties, not calls to property(). */
        JavaValue datasetProperty(Call call) {
            if (!(call.func instanceof Attribute) || !simpleCall(call)
                    || call.args.length < 1 || call.args.length > 2) return null;
            Attribute method = (Attribute) call.func;
            JavaValue receiver = javaValue(method.value);
            if (!"property".equals(method.attr) || receiver == null || receiver.classReference
                    || !isDataSet(receiver.type)) return null;
            String key = null;
            exprType arg = call.args[0];
            if (arg instanceof Str) key = ((Str)arg).s;
            if (arg instanceof Attribute) {
                Attribute a = (Attribute)arg;
                JavaValue owner = javaValue(a.value);
                if (owner != null && owner.classReference && isDataSet(owner.type)) key = a.attr;
            }
            if (key == null) return null;
            if (key.matches("(DEPEND|BUNDLE|CONTEXT)_[0-3]")
                    || Arrays.asList("WEIGHTS", "DELTA_PLUS", "DELTA_MINUS", "BIN_PLUS", "BIN_MINUS").contains(key))
                return instanceType(loadType("org.das2.qds.QDataSet"));
            if ("UNITS".equals(key)) return instanceType(loadType("org.das2.datum.Units"));
            if (Arrays.asList("LABEL", "TITLE", "NAME", "DESCRIPTION", "FORMAT", "SCALE_TYPE").contains(key))
                return instanceType(String.class);
            return null;
        }

        JavaValue javaValue(exprType expression) {
            if (flow.dynamic || !flow.reachable) return null;
            if (expression instanceof Num) {
                Object value = ((Num) expression).n;
                return instanceType(value instanceof Float || value instanceof Double || value instanceof PyFloat
                        ? double.class : value instanceof Long || value instanceof PyLong ? long.class : int.class);
            }
            if (expression instanceof Str) return instanceType(String.class);
            if ((query != null || queryLocalNames || collectCalls) && expression instanceof Dict)
                return new JavaValue(PyDictionary.class, false);
            if (expression instanceof Name) {
                String name = ((Name) expression).id;
                JavaValue value = flow.javaValues.get(name);
                return value != null ? value : unshadowed(name) ? initialTypes.get(name) : null;
            }
            if (completionInference() && expression instanceof BinOp) {
                BinOp b = (BinOp)expression;
                JavaValue left = javaValue(b.left), right = javaValue(b.right);
                if (left != null && right != null && !left.classReference && !right.classReference
                        && (b.op == BinOp.Add || b.op == BinOp.Sub || b.op == BinOp.Mult || b.op == BinOp.Div)) {
                    if ((isDataSet(left.type) && (isDataSet(right.type) || numeric(right.type)))
                            || (isDataSet(right.type) && numeric(left.type)))
                        return instanceType(loadType("org.das2.qds.QDataSet"));
                }
            }
            if (expression instanceof Subscript) {
                Subscript sub = (Subscript)expression;
                JavaValue receiver = javaValue(sub.value);
                if (receiver != null && receiver.type == PyDictionary.class && sub.value instanceof Name) {
                    Map<String, JavaValue> entries = flow.dictionaryEntries.get(((Name)sub.value).id);
                    return entries == null ? null : entries.get(stringIndex(sub));
                }
                if (receiver != null && receiver.type == String.class) return instanceType(String.class);
                if (receiver != null && receiver.type.isArray()) return instanceType(receiver.type.getComponentType());
                if (receiver != null && isDataSet(receiver.type)) return instanceType(loadType("org.das2.qds.QDataSet"));
            }
            if (expression instanceof Attribute) {
                Attribute a = (Attribute) expression;
                if (completionInference() && isInstanceReceiver(a.value)) {
                    Map<String, JavaValue> fields = instanceFields.get(currentClass);
                    if (fields != null && fields.containsKey(a.attr)) return fields.get(a.attr);
                }
                JavaValue receiver = javaValue(a.value);
                if (receiver == null) return null;
                if (receiver.classReference) {
                    try {
                        for (Class<?> nested : receiver.type.getClasses()) {
                            if (nested.getSimpleName().equals(a.attr)) return new JavaValue(nested, true);
                        }
                    } catch (LinkageError | SecurityException ex) { return null; }
                }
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
                        for (PropertyDescriptor property : Introspector.getBeanInfo(receiver.type, Introspector.IGNORE_ALL_BEANINFO).getPropertyDescriptors()) {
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
            if (completionInference()) {
                JavaValue property = datasetProperty(call);
                if (property != null) return property;
            }
            if (call.func instanceof Name) {
                String name = ((Name) call.func).id;
                if (completionInference() && "getParam".equals(name) && unshadowed(name)
                        && predefined.contains(name) && call.starargs == null && call.kwargs == null
                        && call.args.length >= 2) {
                    JavaValue def = javaValue(call.args[1]);
                    if (def != null && !def.classReference && (numeric(def.type) || def.type == String.class)) return def;
                    if (call.args[1] instanceof Name && Arrays.asList("True", "False").contains(((Name)call.args[1]).id)
                            && unshadowed(((Name)call.args[1]).id)) return instanceType(boolean.class);
                }
                if ((query != null || queryLocalNames || collectCalls) && "dict".equals(name) && unshadowed(name))
                    return new JavaValue(PyDictionary.class, false);
                if (flow.importedReturns.containsKey(name)) return instanceType(flow.importedReturns.get(name));
                if (unshadowed(name) && returnHints.containsKey(name)) return instanceType(returnHints.get(name));
            }
            if (!simpleCall(call)) return null;
            JavaValue constructor = javaValue(call.func);
            if (constructor != null && constructor.classReference) {
                return instanceType(constructor.type);
            }
            List<Method> methods = callMethods(call);
            if (methods == null) return null;
            Class<?> type = null;
            for (Method method : returnCandidates(call, methods)) {
                if (type != null && type != method.getReturnType()) return null;
                type = method.getReturnType();
            }
            return instanceType(type);
        }

        JavaValue instanceType(Class<?> type) {
            // Primitive and Python wrapper results have Python rather than Java semantics.
            if (type == null || type == Object.class || PyObject.class.isAssignableFrom(type)) return null;
            return new JavaValue(type, false);
        }

        /** Missing members on a declared interface are advisory: a runtime subtype
         * may supply them. Do not diagnose Python special methods or bean callables. */
        void checkJavaCall(Call call) {
            if (flow.dynamic || complexDepth != 0 || !flow.reachable || !simpleCall(call)) return;
            if (call.func instanceof Name) {
                List<Method> overloads = callMethods(call);
                if (overloads != null && !overloads.isEmpty() && candidates(call, overloads).isEmpty()) {
                    result.javaDiagnostics.add(new JavaDiagnostic(call, "No declared overload accepts " + call.args.length + " positional arguments"));
                }
            }
            if (call.func instanceof Attribute) {
                Attribute a = (Attribute) call.func;
                if (a.attr.startsWith("__")) return;
                JavaValue receiver = javaValue(a.value);
                if (receiver == null || receiver.type.isPrimitive() || receiver.type == String.class
                        || numeric(receiver.type) || javaValue(a) != null) return;
                List<Method> methods = callMethods(call);
                if (methods == null) return;
                if (methods.isEmpty()) {
                    // Jython dynamically exposes BinaryInfixOps on PyQDataSet.
                    if (!receiver.classReference && isDataSet(receiver.type)
                            && adapterMember(a.attr)) return;
                    // Some APIs deliberately return a base type with a richer runtime API.
                    if (!receiver.classReference && (runtimeMember(receiver.type, a.attr)
                            || wrapperMember(receiver.type, a.attr))) return;
                    // Public fields and bean properties can contain Python callables.
                    try {
                        receiver.type.getField(a.attr);
                        return;
                    } catch (NoSuchFieldException ex) {
                        // Continue with the bean check.
                    } catch (LinkageError | SecurityException ex) { return; }
                    try {
                        for (PropertyDescriptor p : Introspector.getBeanInfo(receiver.type, Introspector.IGNORE_ALL_BEANINFO).getPropertyDescriptors()) {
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
                    if ((query != null || queryLocalNames) && node instanceof stmtType && (node.beginLine > queryLine
                        || (node.beginLine == queryLine && node.beginColumn >= queryColumn))) {
                    captureQuery();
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

        /** Apply completion-only runtime conventions at the query boundary too. */
        Class<?> completionType(JavaValue value) {
            if (value == null) return null;
            if (!value.classReference && value.type == java.awt.Graphics.class)
                return java.awt.Graphics2D.class;
            return value.type;
        }

        void captureQuery() {
            if (queryOverrides) {
                if (currentClass != null && !scope.function && !overrideBases.isEmpty()) {
                    Set<String> existing = new HashSet<>();
                    for (stmtType statement : currentClass.body) {
                        if (statement instanceof FunctionDef) existing.add(((FunctionDef) statement).name);
                    }
                    overrideSuggestions = overrideDeclarations(overrideBases, existing);
                }
                throw new QueryComplete();
            }
            if (queryLocalNames) {
                // Only supplement the legacy namespace with definitely bound function locals.
                if (scope.function || complexDepth > 0 || queryLocalNames) {
                    for (String name : flow.defined) {
                        if (!scope.declarations.names.contains(name)) continue;
                        JavaValue value = flow.dynamic ? null : flow.javaValues.get(name);
                        localNames.put(name, completionType(value));
                    }
                }
                throw new QueryComplete();
            }
            if (isInstanceReceiver(query)) {
                Map<String, JavaValue> fields = instanceFields.get(currentClass);
                if (fields != null) for (Map.Entry<String, JavaValue> e : fields.entrySet()) {
                    instanceMembers.put(e.getKey(), completionType(e.getValue()));
                }
                for (stmtType statement : currentClass.body) {
                    if (statement instanceof FunctionDef) instanceMembers.put(((FunctionDef) statement).name, null);
                }
            }
            JavaValue value = javaValue(query);
            queryResult = completionType(value);
            queryClassReference = value != null && value.classReference;
            if (queryResult == null && query instanceof Call) {
                Call call = (Call) query;
                List<Method> overloads = callMethods(call);
                if (overloads != null && simpleCall(call)) {
                    for (Method method : candidates(call, overloads)) {
                        if (queryResult != null && queryResult != method.getReturnType()) {
                            queryResult = null;
                            break;
                        }
                        queryResult = method.getReturnType();
                    }
                }
            }
            throw new QueryComplete();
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
            flow = start.copy();
            narrow(n.test);
            walk(n.body);
            Flow a = flow;
            Flow b = branch(start, n.orelse);
            flow = Flow.merge(a,b);
            return null;
        }
        /** Refine a name on the successful path of a simple isinstance test. */
        void narrow(exprType test) {
            if (!(test instanceof Call) || flow.dynamic) return;
            Call call = (Call) test;
            if (!(call.func instanceof Name) || !"isinstance".equals(((Name) call.func).id)
                    || !unshadowed("isinstance") || !simpleCall(call) || call.args.length != 2
                    || !(call.args[0] instanceof Name)) return;
            JavaValue type = javaValue(call.args[1]);
            if (type == null || !type.classReference) return;
            String name = ((Name) call.args[0]).id;
            JavaValue previous = flow.javaValues.get(name);
            if (previous != null && type.type.isAssignableFrom(previous.type)) return;
            flow.javaValues.put(name, new JavaValue(type.type, false));
        }

        @Override
        public Object visitAssert(Assert n) throws Exception {
            walk(n.test);
            walk(n.msg);
            narrow(n.test);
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

        /** Infer iterator elements without evaluating the iterator. */
        JavaValue iteratorElement(exprType iter) {
            JavaValue value = javaValue(iter);
            if (value != null && !value.classReference) {
                if (value.type.isArray()) return instanceType(value.type.getComponentType());
                if (isDataSet(value.type)) return instanceType(loadType("org.das2.qds.QDataSet"));
                if (value.type == String.class) return instanceType(String.class);
            }
            exprType[] elements = iter instanceof Tuple ? ((Tuple) iter).elts
                : iter instanceof org.python.parser.ast.List ? ((org.python.parser.ast.List) iter).elts : null;
            if (elements != null && elements.length > 0) {
                JavaValue first = javaValue(elements[0]);
                if (first == null || first.classReference) return null;
                for (exprType element : elements) if (!first.equals(javaValue(element))) return null;
                return first;
            }
            if (iter instanceof Call) {
                Call call = (Call) iter;
                if (call.func instanceof Name) {
                    String name = ((Name) call.func).id;
                    if (("range".equals(name) || "xrange".equals(name)) && unshadowed(name)
                            && predefined.contains(name)) return instanceType(int.class);
                }
            }
            return null;
        }

        @Override

        public Object visitFor(For n) throws Exception {
            walk(n.iter);
            Flow start = flow.copy();
            boolean guaranteed = nonempty(n.iter) && !hasEarlyExit(n.body);
            protectReaching();
            complexDepth++;
                JavaValue element = (collectCalls || query != null || queryLocalNames) ? iteratorElement(n.iter) : null;
            target(n.target, false);
                if (element != null && n.target instanceof Name) {
                    flow.javaValues.put(((Name) n.target).id, element);
                }
            walk(n.body);
            complexDepth--;
            // Unknown iterators may be empty; proven nonempty iterators need no zero-trip path.
            if (!guaranteed) flow = Flow.merge(start, flow);
                if (!collectCalls) flow.signatures.clear();
            flow.javaValues.clear();
            flow.allowedStrings.clear();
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
                if (!collectCalls) flow.signatures.clear();
            flow.javaValues.clear();
            flow.kinds.clear();
            flow.allowedStrings.clear();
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
                Declarations modified = new Declarations();
                modified.walk(n.body);
                for (String name : modified.names) {
                    flow.javaValues.remove(name);
                        flow.dictionaryEntries.remove(name);
                    flow.kinds.remove(name);
                    flow.nonCallable.remove(name);
                    flow.signatures.remove(name);
                }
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
                        if ("math".equals(n.module) && (query != null || queryLocalNames || collectCalls)) {
                            Class<?> resultType = mathReturnType(a.name);
                            if (resultType != null) flow.importedReturns.put(name, resultType);
                        }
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
        FunctionDef completionFunction;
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
            flow.externalNamespace = saved.externalNamespace;
            // Imported classes in enclosing scopes are stable enough for reflection.
            for (Map.Entry<String, JavaValue> entry : saved.javaValues.entrySet()) {
                if (entry.getValue().classReference && !d.names.contains(entry.getKey())
                        && !d.globals.contains(entry.getKey())) {
                    flow.javaValues.put(entry.getKey(), entry.getValue());
                }
            }
            for (Map.Entry<String, Class<?>> e : saved.importedReturns.entrySet())
                if (!d.names.contains(e.getKey()) && !d.globals.contains(e.getKey()))
                    flow.importedReturns.put(e.getKey(), e.getValue());
            if (collectNestedCalls) {
                for (Map.Entry<String, FunctionDef> e : saved.signatures.entrySet())
                    if (!d.names.contains(e.getKey()) && !d.globals.contains(e.getKey()))
                        flow.signatures.put(e.getKey(), e.getValue());
            }
            if (args != null) {
                for (exprType a : args.args) target(a, false);
                JavaValue[] hints = completionFunction == null || completionFunction.args != args
                    ? null : (collectCalls ? seedTypes : callTypes).get(completionFunction);
                if (hints != null) for (int i = 0; i < hints.length; i++)
                    if (hints[i] != null && args.args[i] instanceof Name)
                        flow.javaValues.put(((Name) args.args[i]).id, hints[i]);
                if (completionFunction != null && completionFunction.args == args) {
                    applyOverrideHints(completionFunction);
                    if (instanceParameter != null && !overrideBases.isEmpty()) {
                        flow.javaValues.put(instanceParameter, new JavaValue(overrideBases.get(0), false));
                    }
                }
                if (args.vararg != null) bind(args.vararg,null,false);
                if (args.kwarg != null) bind(args.kwarg,null,false);
                scope.writes.clear();
                // unused callback parameters are not warnings
            }
            List<Class<?>> bases = overrideBases;
            if (function) overrideBases = Collections.emptyList();
            walk(body);
            walk(expression);
            overrideBases = bases;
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
                if (collectCalls && !collectNestedCalls) return null;
                FunctionDef previous = completionFunction;
                completionFunction = n;
                String savedParameter = instanceParameter;
                instanceParameter = completionInference() && currentClass != null && !scope.function
                        && n.args.args.length > 0 && n.args.args[0] instanceof Name
                        ? ((Name) n.args.args[0]).id : null;
            nested(n.args,n.body,null,true);
                instanceParameter = savedParameter;
                completionFunction = previous;
            return null;
        }
        @Override
        public Object visitLambda(Lambda n) throws Exception {
            walk(n.args.defaults);
            nested(n.args,null,n.body,true);
            return null;
        }
        /** Use only parameter types shared by every compatible inherited signature. */
        void applyOverrideHints(FunctionDef def) {
            if (overrideBases.isEmpty() || def.args.args.length == 0
                    || def.args.vararg != null || def.args.kwarg != null) return;
            Class<?>[] agreed = null;
            try {
                for (Class<?> base : overrideBases) {
                    List<Method> methods = new ArrayList<>(Arrays.asList(base.getMethods()));
                    for (Class<?> c = base; c != null; c = c.getSuperclass())
                        for (Method m : c.getDeclaredMethods())
                            if (Modifier.isProtected(m.getModifiers())) methods.add(m);
                    for (Method m : methods) {
                        int mod = m.getModifiers();
                        if (!m.getName().equals(def.name) || Modifier.isStatic(mod)
                                || Modifier.isFinal(mod) || m.isBridge() || m.isSynthetic()
                                || m.getParameterCount() != def.args.args.length - 1) continue;
                        Class<?>[] types = m.getParameterTypes();
                        if (agreed == null) agreed = types.clone();
                        else for (int i = 0; i < types.length; i++)
                            if (agreed[i] != types[i]) agreed[i] = null;
                    }
                }
            } catch (LinkageError | SecurityException ex) {
                return;
            }
            if (agreed != null) for (int i = 0; i < agreed.length; i++) {
                exprType arg = def.args.args[i + 1];
                if (arg instanceof Name) {
                    String name = ((Name)arg).id;
                    // Autoplot's Java2D rendering callbacks receive Graphics2D in practice.
                    // Completion-only refinement; do not change ordinary diagnostics.
                    Class<?> hint = agreed[i];
                    if (hint == java.awt.Graphics.class) hint = java.awt.Graphics2D.class;
                    JavaValue v = instanceType(hint);
                    if (v == null) flow.javaValues.remove(name);
                    else flow.javaValues.put(name, v);
                }
            }
        }

        @Override
        public Object visitClassDef(ClassDef n) throws Exception {
            walk(n.bases);
                List<Class<?>> previous = overrideBases;
                overrideBases = new ArrayList<>();
                if (collectCalls || query != null || queryLocalNames) {
                    for (exprType base : n.bases) {
                        JavaValue v = javaValue(base);
                        if (v != null && v.classReference) overrideBases.add(v.type);
                    }
                }
            ClassDef savedClass = currentClass;
            String savedParameter = instanceParameter;
            currentClass = n;
            instanceParameter = null;
            nested(null,n.body,null,false);
            currentClass = savedClass;
            instanceParameter = savedParameter;
                overrideBases = previous;
            bind(n.name,null,false);
            return null;
        }
        AnalysisResult run(Module module) throws Exception {
            Declarations d = new Declarations();
            d.walk(module.body);
            // Collect explicit global assignments across callbacks, irrespective of call order.
            new Walker() {
                @Override public Object visitFunctionDef(FunctionDef n) throws Exception {
                    Declarations local = new Declarations();
                    local.walk(n.body);
                    local.names.retainAll(local.globals);
                    globalWrites.addAll(local.names);
                    walk(n.body);
                    return null;
                }
            }.walk(module.body);
            scope = new Scope(null,d,false);
            scopes.add(scope);
            walk(module.body);
            if (query != null) captureQuery();
            // Only final, definitely dataset-valued module bindings are outputs.
            Set<SimpleNode> outputs = new HashSet<>();
            if (context == ScriptContext.DATA_SOURCE) {
                for (Map.Entry<String, JavaValue> e : flow.javaValues.entrySet()) {
                    if (flow.defined.contains(e.getKey()) && !e.getValue().classReference
                            && isDataSet(e.getValue().type)) {
                        outputs.addAll(flow.reaching.getOrDefault(e.getKey(), Collections.emptySet()));
                    }
                }
            }
            finishScope();
            for (Scope s : scopes) for (Map.Entry<String,Set<SimpleNode>> e : s.writes.entrySet()) {
                String name = e.getKey();
                if (name.startsWith("_")) continue;
                for (SimpleNode node : e.getValue()) {
                    if (s == scope && outputs.contains(node)) continue;
                    // Preserve the historical special treatment of result, except for dead stores.
                    boolean unread = !s.reads.contains(name) && !"result".equals(name);
                    boolean dead = !s.external.contains(name) && s.overwritten.contains(node)
                            && !s.used.contains(node);
                    if (unread || dead) result.unused.add(node);
                }
            }
            return result;
        }
    }

    /** Metadata only: no interpreter or application instance is retained. */
    public static final class ScriptEnvironment {
        private ScriptContext context = ScriptContext.APPLICATION;
        private final Set<String> names = new HashSet<>();
        private final Set<String> functions = new HashSet<>();
        private final Map<String, List<Method>> methods = new HashMap<>();
        private final Map<String, JavaValue> types = new HashMap<>();
        private final Map<String, Class<?>> returnHints = new HashMap<>();

        private void removeSymbol(String name) {
            names.remove(name);
            functions.remove(name);
            methods.remove(name);
            types.remove(name);
            returnHints.remove(name);
        }

        public Set<String> getNames() {
            return Collections.unmodifiableSet(names);
        }
        public List<Method> getMethods(String name) {
            return Collections.unmodifiableList(methods.getOrDefault(name, Collections.emptyList()));
        }
        public void addType(String name, Class<?> type) {
            names.add(name);
            types.put(name, new JavaValue(type, false));
        }
        /** Mirror the application factory's declared-method export rules. */
        public void addScriptContext(Class<?> type) {
            Set<String> existing = new HashSet<>(names);
            for (Method method : type.getDeclaredMethods()) {
                String name = method.getName();
                if (!Modifier.isPublic(method.getModifiers()) || name.startsWith("_")
                        || name.equals("hashCode") || existing.contains(name)) continue;
                names.add(name);
                functions.add(name);
                methods.computeIfAbsent(name, k -> new ArrayList<>()).add(method);
            }
        }
        /** Explicit adapter contract for Java commands returning a generic PyObject. */
        public void addReturnHint(String name, Class<?> type) {
            names.add(name);
            functions.add(name);
            returnHints.put(name, type);
        }
    }

    public static ScriptEnvironment describeEnvironment(org.python.util.PythonInterpreter interp) {
        return describeEnvironment(interp, ScriptContext.APPLICATION);
    }

    public static ScriptEnvironment describeEnvironment(org.python.util.PythonInterpreter interp, ScriptContext context) {
        ScriptEnvironment env = new ScriptEnvironment();
        env.context = Objects.requireNonNull(context);
        PySystemState.initialize();
        collectSymbols(env, PySystemState.builtins);
        collectSymbols(env, interp.getLocals());
        return env;
    }

    private static void collectSymbols(ScriptEnvironment env, PyObject dictionary) {
        PyObject keys = dictionary.invoke("keys");
        for (int i = 0; i < keys.__len__(); i++) {
            PyObject key = keys.__getitem__(i);
            String name = key.toString();
            PyObject value = dictionary.__finditem__(key);
            env.names.add(name);
            env.functions.remove(name);
            env.methods.remove(name);
            env.types.remove(name);
            if (value instanceof PyMethod) value = ((PyMethod) value).im_func;
            if (value instanceof PyFunction || value instanceof PyBuiltinFunction || value instanceof PyReflectedFunction) {
                env.functions.add(name);
                if (value instanceof PyReflectedFunction) {
                    env.methods.put(name, reflectedMethods((PyReflectedFunction) value));
                }
            } else if (value instanceof PyJavaClass) {
                Object type = value.__tojava__(Class.class);
                if (type instanceof Class) env.types.put(name, new JavaValue((Class<?>) type, true));
                env.functions.add(name);
            } else if (value instanceof PyJavaInstance) {
                Object instance = value.__tojava__(Object.class);
                if (instance != null && instance != Py.NoConversion) {
                    Class<?> type = instance.getClass();
                    env.addType(name, type);
                    for (Method method : type.getMethods()) {
                        if (method.getName().equals("__call__")) {
                            env.functions.add(name);
                            env.methods.computeIfAbsent(name, k -> new ArrayList<>()).add(method);
                        }
                    }
                }
            } else if (value != null && value.getClass().getName().startsWith("org.autoplot.")) {
                // DatasetCommand and related commands extend PyObject directly.
                for (Method method : value.getClass().getDeclaredMethods()) {
                    if (Modifier.isPublic(method.getModifiers()) && method.getName().equals("__call__")) {
                        env.functions.add(name);
                        env.methods.computeIfAbsent(name, k -> new ArrayList<>()).add(method);
                    }
                }
            }
        }
    }

    private static final Map<String, ScriptEnvironment> ENVIRONMENTS = new HashMap<>();

    public static synchronized void clearEnvironmentCache() { ENVIRONMENTS.clear(); }

    public static synchronized ScriptEnvironment getEnvironment(boolean appContext) {
        return getEnvironment(appContext ? ScriptContext.APPLICATION : ScriptContext.DATA_SOURCE);
    }

    public static synchronized ScriptEnvironment getEnvironment(ScriptContext context) {
        boolean appContext = Objects.requireNonNull(context) == ScriptContext.APPLICATION;
        String key = context + ":" + Util.isLegacyImports();
        ScriptEnvironment cached = ENVIRONMENTS.get(key);
        if (cached != null) return cached;
        try {
            InteractiveInterpreter interp = JythonUtil.createInterpreter(true);
            if (appContext && Util.isLegacyImports()) {
                try (InputStream in = StaticCodeAnalysis.class.getResourceAsStream("/appContextImports2025.py")) {
                    if (in != null) interp.execfile(in, "/appContextImports2025.py");
                }
            }
            if (!appContext) {
                try (InputStream in = StaticCodeAnalysis.class.getResourceAsStream("/autoplot2025.py")) {
                    if (in != null) {
                        interp.exec("import autoplot2025 as autoplot");
                        interp.execfile(in, "/autoplot2025.py");
                    }
                }
            }
            ScriptEnvironment env = describeEnvironment(interp, context);
            // These are adapter return contracts, not a fallback symbol inventory.
            Class<?> qds = loadType("org.das2.qds.QDataSet");
            if (qds != null) {
                for (String name : Arrays.asList("dataset", "getDataSet")) {
                    if (env.names.contains(name)) env.addReturnHint(name, qds);
                }
            }
            if (!appContext) {
                // Remove implicit application exports, even if a legacy import supplied them.
                Class<?> application = loadType("org.autoplot.ScriptContext2023");
                if (application != null) {
                    for (Method method : application.getDeclaredMethods()) {
                        List<Method> exported = env.methods.get(method.getName());
                        if (exported != null && !exported.isEmpty() && exported.stream().allMatch(m -> application.isAssignableFrom(m.getDeclaringClass()))) {
                            env.removeSymbol(method.getName());
                        }
                    }
                }
                for (String name : Arrays.asList("dom", "scriptContext", "plot", "plotx", "annotation", "fixLayout", "setLayoutOverplot", "addTab", "addMouseModule")) env.removeSymbol(name);
            }
            if (appContext) {
                // Optional application classes: no compile-time dependency on Autoplot.
                addOptionalType(env, "dom", "org.autoplot.dom.Application");
                addOptionalCommand(env, "plot", "external.PlotCommand");
                addOptionalCommand(env, "plotx", "external.PlotCommand");
                addOptionalCommand(env, "annotation", "external.AnnotationCommand");
                addOptionalCommand(env, "fixLayout", "external.FixLayoutCommand");
                Class<?> contextType = loadType("org.autoplot.ScriptContext2023");
                if (contextType != null) {
                    env.addType("scriptContext", contextType);
                    env.addScriptContext(contextType);
                }
            }
            ENVIRONMENTS.put(key, env);
            return env;
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot initialize Autoplot symbols", ex);
        }
    }

    private static boolean isDataSet(Class<?> type) {
        Class<?> qds = loadType("org.das2.qds.QDataSet");
        return qds != null && qds.isAssignableFrom(type);
    }

    /** Recognize adapter methods without constructing a dataset or executing a script. */
    private static boolean adapterMember(String name) {
        for (String className : Arrays.asList("org.autoplot.jythonsupport.PyQDataSet",
                "org.autoplot.jythonsupport.BinaryInfixOps")) {
            Class<?> type = loadType(className);
            if (type == null) continue;
            try {
                for (Method method : type.getMethods()) {
                    if (method.getName().equals(name)) return true;
                }
            } catch (LinkageError | SecurityException ex) { /* Metadata unavailable. */ }
        }
        return false;
    }

    /** Java values can expose additional methods through Jython adapters. */
    private static boolean wrapperMember(Class<?> type, String name) {
        if (type.isArray()) return hasMember(PyArray.class, name);
        for (String base : Arrays.asList("Datum", "DatumRange")) {
            Class<?> javaType = loadType("org.das2.datum." + base);
            if (javaType != null && javaType.isAssignableFrom(type)
                    && hasMember(loadType("org.autoplot.jythonsupport.Py" + base), name)) return true;
        }
        return false;
    }

    private static boolean hasMember(Class<?> type, String name) {
        if (type == null) return false;
        try {
            for (Method method : type.getMethods()) {
                if (method.getName().equals(name)) return true;
            }
        } catch (LinkageError | SecurityException ex) { /* Unknown metadata. */ }
        return false;
    }

    /** Narrow runtime contracts; do not suppress arbitrary missing Java members. */
    private static boolean runtimeMember(Class<?> type, String name) {
        if (type == java.awt.Component.class && hasMember(java.awt.Container.class, name)) return true;
        for (String candidate : Arrays.asList("org.das2.datum.Datum$Long", "org.das2.qds.ArrayDataSet",
                "org.autoplot.dom.Plot")) {
            Class<?> subtype = loadType(candidate);
            if (subtype != null && type.isAssignableFrom(subtype) && hasMember(subtype, name)) return true;
        }
        if (type == java.net.URLConnection.class) {
            for (Method m : java.net.HttpURLConnection.class.getMethods()) {
                if (m.getName().equals(name)) return true;
            }
        }
        if (type.getName().equals("org.das2.graph.Renderer") && name.equals("setTickLabeller")) return true;
        if (type.getSimpleName().equals("FieldHandler") && (type.getName().contains("TimeParser") || type.getName().contains("URITemplate"))
                && (name.equals("getValues") || name.equals("getId"))) return true;
        return false;
    }

    /** Known runtime refinements of a declared dataset interface. */
    private static List<Class<?>> compatibleSubtypes(Class<?> type) {
        List<Class<?>> result = new ArrayList<>();
        if (isDataSet(type)) {
            for (String name : Arrays.asList("org.das2.qds.MutablePropertyDataSet", "org.das2.qds.WritableDataSet")) {
                Class<?> subtype = loadType(name);
                if (subtype != null && type != subtype && type.isAssignableFrom(subtype)) result.add(subtype);
            }
        }
        return result;
    }

    private static Class<?> loadType(String name) {
        try { return Class.forName(name, false, StaticCodeAnalysis.class.getClassLoader()); }
        catch (ClassNotFoundException | LinkageError | SecurityException ex) { return null; }
    }
    private static void addOptionalType(ScriptEnvironment env, String name, String className) {
        Class<?> type = loadType(className);
        if (type != null) env.addType(name, type);
    }
    private static void addOptionalCommand(ScriptEnvironment env, String name, String className) {
        Class<?> type = loadType(className);
        if (type == null) return;
        env.addType(name, type);
        env.functions.add(name);
        List<Method> methods = new ArrayList<>();
        for (Method method : type.getMethods()) if (method.getName().equals("__call__")) methods.add(method);
        env.methods.put(name, methods);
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
                if (!(value instanceof Method)) {
                    return Collections.emptyList();
                }
                methods.add((Method) value);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            return Collections.emptyList();
        }
        return methods;
    }

    /** Analyze complete Jython source without executing it.
     * @param script source text
     * @param appContext true for application scripts, false for data source scripts
     * @param pwd working directory; non-null makes PWD a predefined name
     * @return diagnostic lists, with one-based AST coordinates
     * @throws IllegalStateException if analysis fails
     */
    public static AnalysisResult analyze(String script, boolean appContext, String pwd) {
        return analyze(script, getEnvironment(appContext), pwd);
    }

    public static AnalysisResult analyze(String script, ScriptContext context, String pwd) {
        return analyze(script, getEnvironment(context), pwd);
    }

    private static Analyzer analyzer(ScriptEnvironment env, String pwd) {
        Set<String> names = new HashSet<>(env.names);
        if (pwd != null) names.add("PWD");
        Analyzer analyzer = new Analyzer(names, env.functions, env.methods);
        analyzer.context = env.context;
        analyzer.initialTypes.putAll(env.types);
        analyzer.returnHints.putAll(env.returnHints);
        return analyzer;
    }

    public static AnalysisResult analyze(String script, ScriptEnvironment env, String pwd) {
        try {
            return validatePositions(script, analyzer(env, pwd).run((Module) org.python.core.parser.parse(script, "exec")));
        } catch (Exception ex) { throw new IllegalStateException("Static analysis failed", ex); }
    }

    /** Repair uniquely identifiable names on the reported line. Keep uncertain diagnostics
     * separately so legacy editor callers never paint unrelated text. */
    private static AnalysisResult validatePositions(String script, AnalysisResult result) {
        String[] lines = script.split("\\r?\\n", -1);
        for (List<SimpleNode> nodes : Arrays.asList(result.undefined, result.unused, result.possiblyUndefined)) {
            nodes.removeIf(node -> !validateName(lines, node));
        }
        result.typeChanges.removeIf(d -> !validateName(lines, d.node));
        return result;
    }

    private static boolean validateName(String[] lines, SimpleNode node) {
        if (!(node instanceof Name)) return true;
        if (node.beginLine < 1 || node.beginLine > lines.length) return false;
        String line = lines[node.beginLine - 1];
        String name = ((Name) node).id;
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "(?<![\\w])" + java.util.regex.Pattern.quote(name) + "(?![\\w])").matcher(line);
        int unique = -1, count = 0;
        while (matcher.find()) {
            if (matcher.start() == node.beginColumn - 1) return true;
            unique = matcher.start();
            count++;
        }
        if (count != 1) return false;
        node.beginColumn = unique + 1;
        return true;
    }

    /** Optional, thread-local observer for the read-only completion inspector.
     * Normal editor completion does not retain any source or trace.
     */
    private static final ThreadLocal<StringBuilder> COMPLETION_TRACE = new ThreadLocal<>();

    public static StringBuilder setCompletionTrace(StringBuilder trace) {
        StringBuilder previous = COMPLETION_TRACE.get();
        if (trace == null) COMPLETION_TRACE.remove();
        else COMPLETION_TRACE.set(trace);
        return previous;
    }

    public static void traceCompletion(String message) {
        StringBuilder trace = COMPLETION_TRACE.get();
        if (trace == null) return;
        for (String line : message.split("\n", -1)) trace.append("# ").append(line).append('\n');
    }

    private static void traceAcceptedSource(String candidate, int caretLine, int attempt) {
        StringBuilder trace = COMPLETION_TRACE.get();
        if (trace == null) return;
        trace.append("# Accepted parser input (caret line ").append(caretLine)
                .append(", recovery retries ").append(attempt).append("):\n");
        String[] lines = candidate.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            trace.append("# ").append(i + 1).append(i + 1 == caretLine ? " > | " : "   | ")
                    .append(lines[i]).append('\n');
        }
        trace.append('\n');
    }

    private static final class QueryComplete extends RuntimeException { }

    /**
     * Parse a completion-only copy. Prefer the entire document, including
     * evidence after the caret (e.g. Java callback calls and getParam lists).
     * On a syntax error strictly after the caret, drop the offending line
     * and its suffix. Retry a bounded number of times for unfinished suites
     * and EOF errors. Never remove the caret line or hide an earlier error.
     * Ordinary linting continues to parse the unmodified document.
     */
    private static Module parseCompletionModule(String script, int caretLine) {
        String candidate = script;
        String[] lines = null;
        int remaining = 0;
        for (int attempt = 0; ; attempt++) {
            try {
                Module module = (Module) org.python.core.parser.parse(candidate, "exec");
                traceAcceptedSource(candidate, caretLine, attempt);
                return module;
            } catch (PySyntaxError ex) {
                if (attempt >= 8) throw ex;
                int errorLine = 0;
                // Jython 2.2 SyntaxError.value: (message, (file, line, column, text)).
                try {
                    PyObject line = ex.value.__getitem__(1).__getitem__(1);
                    if (line instanceof PyInteger) errorLine = ((PyInteger) line).getValue();
                } catch (RuntimeException invalidLocation) {
                    throw ex;
                }
                if (COMPLETION_TRACE.get() != null) traceCompletion("Parser rejected line " + errorLine);
                if (errorLine <= caretLine) throw ex;
                if (lines == null) {
                    lines = script.split("\n", -1);
                    remaining = lines.length;
                }
                int keep = Math.min(remaining - 1, errorLine - 1);
                if (keep < caretLine) throw ex;
                remaining = keep;
                if (COMPLETION_TRACE.get() != null) traceCompletion("Discarding lines after " + keep + " from the analysis copy");
                candidate = String.join("\n", Arrays.copyOf(lines, remaining)) + "\n";
            }
        }
    }

    /** Query a Java expression before a statement at a one-based source position.
     * Allows recovery from syntax errors after the query line. Unknown or ambiguous types return null. */
    public static Class<?> getInferredType(String script, String expression, int line, int column,
            ScriptEnvironment env) {
        return inferType(script, expression, line, column, env, false);
    }

    private static Module prepareCompletion(Analyzer target, ScriptEnvironment env, String script) throws Exception {
        if (COMPLETION_TRACE.get() != null) traceCompletion(target.queryLocalNames
                ? "Local-name/type inventory" : "Expression type or Python instance members");
        Module module = parseCompletionModule(script, target.queryLine);
        Analyzer evidence = analyzer(env, null);
        evidence.collectCalls = true;
        evidence.run(module);
        Analyzer nestedEvidence = analyzer(env, null);
        nestedEvidence.collectCalls = true;
        nestedEvidence.collectNestedCalls = true;
        nestedEvidence.seedTypes.putAll(evidence.callTypes);
        nestedEvidence.run(module);
        target.callTypes.putAll(nestedEvidence.callTypes);
        target.instanceFields.putAll(nestedEvidence.instanceFields);
        return module;
    }

    /** Definitely assigned names in the current function, with optional Java types.
     * A null map value means the name is known but its Java type is not.
     * Coordinates are one-based; the recovered source must contain a statement at the caret.
     */
    public static Map<String, Class<?>> getLocalCompletionNames(String script,
            int line, int column, boolean appContext) {
        ScriptEnvironment env = getEnvironment(appContext);
        Analyzer a = analyzer(env, null);
        a.queryLocalNames = true;
        a.queryLine = line;
        a.queryColumn = column;
        try {
            a.run(prepareCompletion(a, env, script));
        }
        catch (QueryComplete done) {
            return a.localNames;
        }
        catch (Exception ex) {
            throw new IllegalStateException("Local name query failed", ex);
        }
        return Collections.emptyMap();
    }

    /**
     * Completion policy at the start of a direct class-suite statement.
     * Returns null outside this context, or a (possibly empty) exclusive list.
     * A repaired pass identifies the actual AST scope without running user code.
     */
    public static List<String> queryClassBodyCompletions(String script, int caret) {
        if (caret < 0 || caret > script.length()) return null;
        int start = script.lastIndexOf('\n', caret - 1) + 1;
        java.util.regex.Matcher match = java.util.regex.Pattern.compile(
                "([ \t]+)([a-zA-Z_][a-zA-Z_0-9]*)?").matcher(script.substring(start, caret));
        if (!match.matches()) return null;
        int end = script.indexOf('\n', caret);
        if (end < 0) end = script.length();
        if (!script.substring(caret, end).trim().isEmpty()) return null;

        final String prefix = match.group(2) == null ? "" : match.group(2);
        final int line = script.substring(0, start).split("\n", -1).length;
        String head = script.substring(0, start) + match.group(1) + "pass";
        // Prefer the complete document. Recover when later editing is incomplete.
        for (String repaired : new String[]{head + script.substring(end), head + "\n"}) {
            final List<String> choices = new ArrayList<>();
            final boolean[] found = {false};
            try {
                traceCompletion("Checking direct class-body scope (pass placeholder)");
                Module module = parseCompletionModule(repaired, line);
                new Walker() {
                    @Override
                    public Object visitClassDef(ClassDef n) throws Exception {
                        for (int i = 0; i < n.body.length; i++) {
                            stmtType stmt = n.body[i];
                            if (stmt instanceof Pass && stmt.beginLine == line) {
                                found[0] = true;
                                if ("def".startsWith(prefix)) choices.add("def ");
                                // A docstring belongs before every other class statement.
                                if (prefix.isEmpty() && i == 0
                                        && !(n.body.length > 1 && n.body[1] instanceof Expr
                                        && ((Expr) n.body[1]).value instanceof Str)) {
                                    choices.add("\"\"\"");
                                }
                                return null;
                            }
                        }
                        walk(n.body);
                        return null;
                    }
                }.walk(module.body);
                return found[0] ? choices : null;
            } catch (Exception | LinkageError ex) {
                // A later syntax error may be unrelated to the caret.
            }
        }
        return null;
    }

    /** Suggest inherited Java method declarations at an incomplete def header. */
    public static List<String> getOverrideCompletions(String script, int caret, boolean appContext) {
        if (caret < 0 || caret > script.length()) return Collections.emptyList();
        int start = script.lastIndexOf('\n', caret - 1) + 1;
        java.util.regex.Matcher match = java.util.regex.Pattern.compile(
                "([ \t]*)def[ \t]+([a-zA-Z_][a-zA-Z_0-9]*)?").matcher(script.substring(start, caret));
        if (!match.matches()) return Collections.emptyList();
        int end = script.indexOf('\n', caret);
        if (end < 0) end = script.length();
        if (!script.substring(caret, end).trim().isEmpty()) return Collections.emptyList();
        String prefix = match.group(2) == null ? "" : match.group(2);
        String repaired = script.substring(0, start) + match.group(1) + "pass" + script.substring(end);
        Analyzer a = analyzer(getEnvironment(appContext), null);
        a.queryLocalNames = true;
        a.queryOverrides = true;
        a.queryLine = script.substring(0, start).split("\n", -1).length;
        a.queryColumn = 1;
        try {
            traceCompletion("Inherited Java method declarations (pass placeholder)");
            a.run(parseCompletionModule(repaired, a.queryLine));
        } catch (QueryComplete done) {
            List<String> matches = new ArrayList<>();
            for (String declaration : a.overrideSuggestions) {
                if (declaration.startsWith(prefix)) matches.add(declaration);
            }
            return matches;
        } catch (Exception | LinkageError ex) {
            return Collections.emptyList();
        }
        return Collections.emptyList();
    }

    private static List<String> overrideDeclarations(List<Class<?>> bases, Set<String> existing) {
        Map<String, Method> methods = new TreeMap<>();
        for (Class<?> base : bases) {
            List<Method> candidates = new ArrayList<>(Arrays.asList(base.getMethods()));
            for (Class<?> c = base; c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isProtected(m.getModifiers())) candidates.add(m);
                }
            }
            for (Method m : candidates) {
                int mod = m.getModifiers();
                if (Modifier.isStatic(mod) || Modifier.isFinal(mod) || m.isBridge()
                        || m.isSynthetic() || existing.contains(m.getName())
                        || m.getDeclaringClass() == Object.class) continue;
                String key = m.getName() + ":" + m.getParameterCount();
                if (!methods.containsKey(key)) methods.put(key, m);
            }
        }
        List<String> result = new ArrayList<>();
        for (Method m : methods.values()) {
            StringBuilder declaration = new StringBuilder(m.getName()).append("(self");
            java.lang.reflect.Parameter[] parameters = m.getParameters();
            for (int i = 0; i < parameters.length; i++) {
                Class<?> type = parameters[i].getType();
                String name = parameters[i].isNamePresent() ? parameters[i].getName() : "arg" + (i + 1);
                if (parameters.length == 1 && java.awt.Graphics.class.isAssignableFrom(type)) name = "g";
                if (parameters.length == 1 && java.util.EventObject.class.isAssignableFrom(type)) name = "evt";
                declaration.append(", ").append(name);
            }
            result.add(declaration.append("):").toString());
        }
        return result;
    }

    /** Return literal string choices for a caret inside a complete string expression.
     * The first entry is the decoded prefix length; subsequent entries are choices.
     * An empty result means no recognized enumeration context.
     */
    public static List<String> getAllowedValueCompletions(String script, int caret, boolean appContext) {
        return queryAllowedValues(script, caret, appContext, false);
    }

    /** Whole-value choices, preceded by lengths to the left and right of the caret. */
    public static List<String> getAllowedValueReplacements(String script, int caret, boolean appContext) {
        return queryAllowedValues(script, caret, appContext, true);
    }

    /** Choices for an empty dictionary entry. */
    public static List<String> getConstraintKeyInsertions(String script, int caret, boolean appContext) {
        List<String> choices = queryConstraintKeyInsertions(script, caret, appContext);
        return choices == null ? Collections.emptyList() : choices;
    }

    /** Null means not a recognized key position; an empty list is an exclusive context. */
    public static List<String> queryConstraintKeyInsertions(String script, int caret, boolean appContext) {
        if (caret < 0 || caret > script.length()) return null;
        int left = caret, right = caret;
        while (left > 0 && Character.isWhitespace(script.charAt(left - 1))) left--;
        while (right < script.length() && Character.isWhitespace(script.charAt(right))) right++;
        if (left == 0 || right == script.length() || "{,".indexOf(script.charAt(left - 1)) < 0
                || "},".indexOf(script.charAt(right)) < 0) return null;
        String repaired = script.substring(0, caret) + "'': None" + script.substring(caret);
        List<String> choices = getAllowedValueReplacements(repaired, caret + 1, appContext);
        return choices.isEmpty() ? null : choices.subList(2, choices.size());
    }

    private static List<String> queryAllowedValues(String script, int caret, boolean appContext,
            boolean replaceWhole) {
        String marker = "__AUTOPLOT_ENUM_CARET__";
        if (caret < 0 || caret > script.length() || script.contains(marker)) return Collections.emptyList();
        Analyzer a = analyzer(getEnvironment(appContext), null);
        a.enumMarker = marker;
        a.enumReplaceWhole = replaceWhole;
        try {
            String marked = script.substring(0, caret) + marker + script.substring(caret);
            int caretLine = script.substring(0, caret).split("\n", -1).length;
            traceCompletion("String enumeration/constraint query (artificial caret marker)");
            a.run(parseCompletionModule(marked, caretLine));
        } catch (QueryComplete done) {
            List<String> result = new ArrayList<>();
            result.add(Integer.toString(a.enumPrefixLength));
            if (replaceWhole) result.add(Integer.toString(a.enumSuffixLength));
            result.addAll(a.enumMatches);
            return result;
        } catch (Exception ex) {
            return Collections.emptyList();
        }
        return Collections.emptyList();
    }

    /** Completion queries must not confuse class references with instances. */
    public static Class<?> getInferredInstanceType(String script, String expression,
            int line, int column, boolean appContext) {
        return inferType(script, expression, line, column, getEnvironment(appContext), true);
    }

    /** Python members of the enclosing instance, without executing its class. */
    public static Map<String, Class<?>> getInstanceCompletionMembers(String script, String expression,
            int line, int column, boolean appContext) {
        ScriptEnvironment env = getEnvironment(appContext);
        Analyzer a = analyzer(env, null);
        Module expr = (Module) org.python.core.parser.parse(expression + "\n", "exec");
        if (expr.body.length != 1 || !(expr.body[0] instanceof Expr)) return Collections.emptyMap();
        a.query = ((Expr) expr.body[0]).value;
        a.queryLine = line;
        a.queryColumn = column;
        try {
            a.run(prepareCompletion(a, env, script));
        } catch (QueryComplete done) {
            return a.instanceMembers;
        } catch (Exception ex) {
            throw new IllegalStateException("Instance member query failed", ex);
        }
        return a.instanceMembers;
    }

    private static Class<?> inferType(String script, String expression, int line, int column,
            ScriptEnvironment env, boolean instanceOnly) {
        Analyzer analyzer = analyzer(env, null);
        Module expr = (Module) org.python.core.parser.parse(expression + "\n", "exec");
        if (expr.body.length != 1 || !(expr.body[0] instanceof Expr)) return null;
        analyzer.query = ((Expr) expr.body[0]).value;
        analyzer.queryLine = line;
        analyzer.queryColumn = column;
        try {
            analyzer.run(prepareCompletion(analyzer, env, script));
        }
        catch (QueryComplete done) {
            return instanceOnly && analyzer.queryClassReference ? null : analyzer.queryResult;
        }
        catch (Exception ex) { throw new IllegalStateException("Type query failed", ex); }
        return instanceOnly && analyzer.queryClassReference ? null : analyzer.queryResult;
    }

    public static Class<?> getInferredType(String script, String expression, int line, int column,
            boolean appContext) {
        return getInferredType(script, expression, line, column, getEnvironment(appContext));
    }

    public static Class<?> getInferredType(String script, String expression, int line, int column, ScriptContext context) {
        return getInferredType(script, expression, line, column, getEnvironment(context));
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
            return validatePositions(script, new Analyzer(predefined, functions, javaFunctions).run(module));
        }
        catch (Exception ex) {
            throw new IllegalStateException("Static analysis failed",ex);
        }
    }
    public static List<SimpleNode> showReadButNotAssigned(String script, boolean appContext, String pwd) {
        return analyze(script,appContext,pwd).undefined;
    }
    public static List<SimpleNode> showReassignFunctionCall(String script, boolean appContext, String pwd) {
        AnalysisResult result = analyze(script, appContext, pwd);
        return new ArrayList<>(result.nonCallable);
    }
    public static List<SimpleNode> showWriteWithoutRead(String script, ScriptContext context, String pwd) {
        return analyze(script, context, pwd).unused;
    }
    public static List<SimpleNode> showWriteWithoutRead(String script, boolean appContext, String pwd) {
        return analyze(script, appContext, pwd).unused;
    }
    public static List<SimpleNode> showWriteWithoutRead(String script) {
        return analyze(script,true,null).unused;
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
