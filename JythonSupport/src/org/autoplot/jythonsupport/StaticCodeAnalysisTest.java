package org.autoplot.jythonsupport;

import java.util.*;

/** Standalone regression tests; no JUnit dependency. */
public class StaticCodeAnalysisTest {
    private static int count;
    private static void check(String script, int undefined, int unused, int calls) {
        StaticCodeAnalysis.AnalysisResult r = StaticCodeAnalysis.analyze(script,
                new HashSet<>(Arrays.asList("range", "xrange", "None", "condition", "Exception", "zeros", "plot")));
        if (r.undefined.size()!=undefined || r.unused.size()!=unused || r.nonCallable.size()!=calls) {
            throw new AssertionError(script + "\nundefined=" + r.undefined + " unused=" + r.unused + " calls=" + r.nonCallable);
        }
        count++;
    }
    private static void operations(String script, int expected) {
        StaticCodeAnalysis.AnalysisResult result = StaticCodeAnalysis.analyze(script,
                new HashSet<>(Arrays.asList("zeros", "None", "condition")));
        if (result.invalidOperations.size() != expected) {
            throw new AssertionError(script + "\nInvalid operations: " + result.invalidOperations);
        }
        count++;
    }

    private static void diagnostics(String script, int... expected) {
        System.err.println("```python");
        System.err.println(script);
        System.err.println("```");

        StaticCodeAnalysis.AnalysisResult r
                = StaticCodeAnalysis.analyze(script,
                        new HashSet<>(Arrays.asList("condition", "zeros")));

        String[] categories = {
            "Discarded comparisons",
            "Duplicate keys",
            "Unreachable code",
            "Argument errors",
            "Unpacking errors"
        };

        int[] actual = {
            r.discardedComparisons.size(),
            r.duplicateKeys.size(),
            r.unreachable.size(),
            r.argumentErrors.size(),
            r.unpackingErrors.size()
        };

        for (int i = 0; i < actual.length; i++) {
            if (actual[i] != 0 || expected[i] != 0) {
                System.err.printf(
                        "  %s: %d (expected %d)%n",
                        categories[i], actual[i], expected[i]);
            }
        }

        if (!Arrays.equals(actual, expected)) {
            throw new AssertionError(
                    script + " got " + Arrays.toString(actual));
        }

        System.err.println("PASS");
        System.err.println();

        count++;
    }

    public static class ExampleContext {
        public java.awt.Component addMouseModule(Object plot, String label, Object listener) { return null; }
        public void addTab(String label, javax.swing.JComponent component) { }
        public void setLayoutOverplot(int count) { }
        public void plot(int count) { }
        public void _hidden() { }
    }

    private static void environmentTests() {
        org.python.util.InteractiveInterpreter interp = new org.python.util.InteractiveInterpreter();
        interp.set("context", new ExampleContext());
        interp.exec("bound=context.addMouseModule\nplot=lambda x: x");
        StaticCodeAnalysis.ScriptEnvironment env = StaticCodeAnalysis.describeEnvironment(interp);
        if (env.getMethods("bound").isEmpty()) throw new AssertionError("bound method");
        if (env.getNames().contains("addTab")) throw new AssertionError("data source context");
        env.addScriptContext(ExampleContext.class);
        for (String name : Arrays.asList("addMouseModule", "addTab", "setLayoutOverplot")) {
            if (env.getMethods(name).isEmpty()) throw new AssertionError(name);
        }
        if (!env.getMethods("plot").isEmpty() || env.getNames().contains("_hidden")) throw new AssertionError("export precedence");
        String script = "a=addMouseModule(None,'test',None)\nprint a\n";
        if (StaticCodeAnalysis.getInferredType(script, "a", 2, 1, env) != java.awt.Component.class) throw new AssertionError("point type");
        if (StaticCodeAnalysis.getInferredType(script, "a", 1, 1, env) != null) throw new AssertionError("premature type");
        if (StaticCodeAnalysis.getInferredType(script, "addTab('test',None)", 2, 1, env) != void.class) throw new AssertionError("void type");
        if (!StaticCodeAnalysis.analyze(script, env, null).undefined.isEmpty()) throw new AssertionError("context symbols");
        System.err.println("PASS: bound methods, context exports, precedence and point queries");
        count++;
    }

    private static void contextCheck(String script, StaticCodeAnalysis.ScriptEnvironment env,
            int undefined, int unused, int javaErrors) {
        StaticCodeAnalysis.AnalysisResult r = StaticCodeAnalysis.analyze(script, env, null);
        System.err.printf("%s%n  undefined=%d/%d unused=%d/%d Java=%d/%d%n", script,
                r.undefined.size(), undefined, r.unused.size(), unused,
                r.javaDiagnostics.size(), javaErrors);
        if (r.undefined.size() != undefined || r.unused.size() != unused
                || r.javaDiagnostics.size() != javaErrors) throw new AssertionError(script);
        System.err.println("PASS");
        count++;
    }

    private static void contextTests() {
        org.python.util.InteractiveInterpreter interp = new org.python.util.InteractiveInterpreter();
        StaticCodeAnalysis.ScriptEnvironment app = StaticCodeAnalysis.describeEnvironment(interp,
                StaticCodeAnalysis.ScriptContext.APPLICATION);
        StaticCodeAnalysis.ScriptEnvironment data = StaticCodeAnalysis.describeEnvironment(interp,
                StaticCodeAnalysis.ScriptContext.DATA_SOURCE);
        app.addScriptContext(ExampleContext.class);
        Class<?> qds;
        try { qds = Class.forName("org.das2.qds.QDataSet"); }
        catch (ClassNotFoundException ex) { throw new AssertionError(ex); }
        for (StaticCodeAnalysis.ScriptEnvironment env : Arrays.asList(app, data)) {
            env.addReturnHint("dataset", qds);
            contextCheck("ds=dataset([1,2])\nds.putProperty('TITLE','test')\n", env, 0, 0, 0);
            contextCheck("ds=dataset([1,2])\nds.nonexistentMethod()\n", env, 0, 0, 1);
            contextCheck("def f():\n    ds=dataset([1,2])\n", env, 0, 1, 0);
        }
        contextCheck("ds=dataset([1,2])\n", app, 0, 1, 0);
        contextCheck("ds=dataset([1,2])\n", data, 0, 0, 0);
        contextCheck("ds=dataset([1])\nds=dataset([2])\n", data, 0, 1, 0);
        contextCheck("result=dataset([1])\nresult=dataset([2])\n", data, 0, 1, 0);
        contextCheck("n=1\n", data, 0, 1, 0);
        String calls = "setLayoutOverplot(2)\naddTab('test',None)\naddMouseModule(None,'test',None)\n";
        contextCheck(calls, app, 0, 0, 0);
        contextCheck(calls, data, 3, 0, 0);
        contextCheck(calls, app, 0, 0, 0);
        for (boolean application : new boolean[]{true,false,true}) {
            StaticCodeAnalysis.ScriptEnvironment env = StaticCodeAnalysis.getEnvironment(application);
            contextCheck("setLayoutOverplot(2)\n", env, application ? 0 : 1, 0, 0);
        }
    }

    public static class Overloads {
        public org.das2.qds.QDataSet rand(int n) { return null; }
        public org.das2.qds.QDataSet cos(org.das2.qds.QDataSet ds) { return null; }
        public double cos(double x) { return x; }
        public java.io.File getFile(String s) { return null; }
        public String group(int n) { return null; }
        public java.awt.Dimension datumRange(org.das2.qds.QDataSet ds) { return null; }
    }

    private static void version09Tests() {
        org.python.util.InteractiveInterpreter interp = new org.python.util.InteractiveInterpreter();
        StaticCodeAnalysis.ScriptEnvironment env = StaticCodeAnalysis.describeEnvironment(interp,
                StaticCodeAnalysis.ScriptContext.DATA_SOURCE);
        env.addScriptContext(Overloads.class);
        String script = "n=10\na=rand(n)\nb=cos(a)\nc=cos(rand(n))\nd=cos(0.5)\ne=cos(cos(a))\n";
        contextCheck(script, env, 0, 1, 0);
        if (StaticCodeAnalysis.getInferredType(script, "d", 7, 1, env) != double.class)
            throw new AssertionError("scalar overload");
        if (StaticCodeAnalysis.getInferredType(script, "e", 7, 1, env) != org.das2.qds.QDataSet.class)
            throw new AssertionError("nested overload");
        StaticCodeAnalysis.AnalysisResult r = StaticCodeAnalysis.analyze(
                "ff=getFile('test')\nff=group(1)\nrange=rand(10)\nrange=datumRange(range)\n", env, null);
        if (r.typeChanges.size() != 1 || !r.typeChanges.get(0).message.contains("File to String"))
            throw new AssertionError("type changes");
        System.err.println("PASS: incompatible reuse and intentional conversion");
        count++;
        r = StaticCodeAnalysis.analyze("for i in items:\n    if condition:\n        x_real=1\nprint x_real\n", new HashSet<>(Arrays.asList("items", "condition")));
        if (!r.undefined.isEmpty() || r.possiblyUndefined.size() != 1) throw new AssertionError("conditional assignment");
        System.err.println("PASS: conditional assignment retained internally");
        count++;
        String positions = "dsb.nextRecord([i, x_real, x_imag, y_real, y_imag])\n\nplot(dsb)\n";
        r = StaticCodeAnalysis.analyze(positions, new HashSet<>(Arrays.asList("dsb", "i", "plot")));
        if (r.undefined.size() != 4) throw new AssertionError("name positions");
        for (org.python.parser.SimpleNode node : r.undefined) {
            String name = ((org.python.parser.ast.Name) node).id;
            if (!positions.split("\\n")[node.beginLine-1].startsWith(name, node.beginColumn-1))
                throw new AssertionError("bad source position " + name);
        }
        System.err.println("PASS: source positions");
        count++;
    }

    /** Minimal reproductions from the real-script batch catalog. */
    private static void batchTests() {
        org.python.util.InteractiveInterpreter interp = new org.python.util.InteractiveInterpreter();
        StaticCodeAnalysis.ScriptEnvironment env = StaticCodeAnalysis.describeEnvironment(interp);
        env.addScriptContext(Overloads.class);
        contextCheck("ds=rand(10)\nprint ds.eq(0), ds.gt(1), ds.equals(ds)\n", env, 0, 0, 0);
        contextCheck("ds=rand(10)\nds.nonexistentMethod()\n", env, 0, 0, 1);
        contextCheck("from java.awt.geom import Point2D\np=Point2D.Double(1,2)\nprint p.getX()\n", env, 0, 0, 0);
        contextCheck("from java.awt.geom import Point2D\nPoint2D.Bogus(1,2)\n", env, 0, 0, 1);
        contextCheck("from java.awt.geom import Line2D\ndef f():\n    return Line2D.Double(1,2,3,4)\nprint f()\n", env, 0, 0, 0);
        contextCheck("from java.net import URL\nc=URL('https://example.com').openConnection()\nc.setRequestMethod('POST')\n", env, 0, 0, 0);
        check("def f():\n    global xr\n    xr=1\ndef g():\n    global xr\n    print xr\n",0,0,0);
        contextCheck("execfile('external.jy')\ngetSecret('key')\n", env, 0, 0, 0);
    }

    public static void main(String[] args) {
        check("x=1\nprint x\n",0,0,0);
        check("print missing\n",1,0,0);
        check("x=1\n",0,1,0);
        check("def f(x):\n    return x\nprint x\n",1,0,0);
        check("def f():\n    return gain\ngain=1\nprint f()\n",0,0,0);
        check("x=1\ndef f():\n    print x\n    x=2\n",1,1,0);
        check("if condition:\n    x=1\nelse:\n    x=2\nprint x\n",0,0,0);
        check("if condition:\n    x=1\nprint x\n",0,0,0);
        check("if condition:\n    x=1\nelse:\n    print x\n",1,0,0);
        check("result=zeros(100)\niout=0\nfor i in xrange(10):\n    for j in xrange(10):\n        result[iout]=i+j\n        iout=iout+1\n",0,0,0);
        check("a=[i*2 for i in range(10) if i>3]\nprint a\n",0,0,0);
        check("try:\n    ds=1\nexcept Exception:\n    ds=2\nprint ds\n",0,0,0);
        check("key=1\ndef f():\n    global key\n    key=2\nprint key\n",0,0,0);
        check("x=1\nx()\n",0,0,1);
        check("f=range\nf=xrange\nprint f(3)\n",0,1,0);
        check("A=5\nA=6\nif A==6:\n    print 'yes'\n",0,1,0);
        check("A=5\nif condition:\n    A=6\nprint A\n",0,0,0);
        check("A=5\nif condition:\n    A=6\nelse:\n    A=7\nprint A\n",0,1,0);
        check("A=5\nprint A\nA=6\nprint A\n",0,0,0);
        check("import java.lang\nprint java\n",0,0,0);
        check("x=0\nx+=1\nprint x\n",0,0,0);
        check("f=lambda x: x+1\nprint f(2)\n",0,0,0);
        check("from foo import *\nprint unknown\n",0,0,0);
        check("for i in xrange(10):\n    for j in xrange(10):\n        Bob=2\nprint Bob\n",0,2,0);
        check("for i in xrange(0):\n    Bob=2\nprint Bob\n",0,1,0);
        check("for i in xrange(10,0,-1):\n    Bob=2\nprint Bob\n",0,1,0);
        check("for i in [1]:\n    Bob=2\nprint Bob\n",0,1,0);
        check("for i in xrange(10):\n    if condition:\n        break\n    Bob=2\nprint Bob\n",0,1,0);
        operations("d=zeros(10)\nzeros[2]=0\nprint d\n", 1);
        operations("d=zeros(10)\nd[2]=0\nprint d\n", 0);
        operations("print zeros[2]\n", 1);
        operations("x=5\nprint x[0]\n", 1);
        operations("x=None\nx.foo()\n", 1);
        operations("x=(1,2,3)\nx[0]=5\n", 1);
        operations("x=(1,2,3)\nprint x[0]\n", 0);
        operations("zeros=[1,2,3]\nzeros[0]=5\n", 0);
        operations("f=zeros\nf[0]=5\n", 1);
        operations("if condition:\n    x=5\nelse:\n    x=[1]\nprint x[0]\n", 0);
        operations("def f():\n    return 1\nf[0]=2\n", 1);
        operations("x=[1]\nx[0]=2\n", 0);
        operations("from foo import *\nzeros[0]=2\n", 0);
        check("x=None\nx()\n", 0, 0, 1);
        diagnostics("x=1\nx==2\n", 1,0,0,0,0);
        diagnostics("x=1\nif x==2:\n    print x\n", 0,0,0,0,0);
        diagnostics("d={'Bx':1,'Bx':2}\n", 0,1,0,0,0);
        diagnostics("d={1:1,+1:2,'1':3}\n", 0,1,0,0,0);
        diagnostics("d={'x':1,'y':2}\n", 0,0,0,0,0);
        diagnostics("def f():\n    return 1\n    print 2\n", 0,0,1,0,0);
        diagnostics("def f():\n    if condition:\n        return 1\n    print 2\n", 0,0,0,0,0);
        diagnostics("for x in [1]:\n    break\n    print x\nprint 2\n", 0,0,1,0,0);
        diagnostics("def f(a,b=2):\n    return a+b\nf()\nf(1,2,3)\nf(1,a=2)\nf(1,c=2)\n", 0,0,0,4,0);
        diagnostics("def f(a,b=2):\n    return a+b\nf(1)\nf(b=3,a=2)\n", 0,0,0,0,0);
        diagnostics("def f(a,*args,**kw):\n    return a\nf(1,2,c=3)\n", 0,0,0,0,0);
        diagnostics("def f(a):\n    return a\nf(*zeros(1))\n", 0,0,0,0,0);
        diagnostics("def f(a):\n    return a\nf=zeros\nf()\n", 0,0,0,0,0);
        diagnostics("a,b=(1,2,3)\n", 0,0,0,0,1);
        diagnostics("def f():\n    return 1,2,3\na,b=f()\n", 0,0,0,0,1);
        diagnostics("def f():\n    if condition:\n        return 1,2\n    return 1,2,3\na,b=f()\n", 0,0,0,0,0);
        diagnostics("def f():\n    return 1,2,3\na,b,c=f()\n", 0,0,0,0,0);
        // Real calibration bug: Bz was silently omitted from the output bundle.
        check("time,bx,by,bz=zeros(4)\nresult=plot(time,bx,by,bx)\n",0,1,0);
        if (!StaticCodeAnalysis.showReadButNotAssigned("print len([])\n",false,null).isEmpty()) throw new AssertionError("builtins");
        check("try:\n    x=1\nexcept Exception:\n    x=2\nelse:\n    x=3\nprint x\n",0,0,0);
        check("try:\n    x=1\nexcept Exception:\n    pass\nprint x\n",0,0,0);
        check("try:\n    x=1\nexcept Exception, e:\n    print e\n    x=2\nprint x\n",0,0,0);
        environmentTests();
        contextTests();
        version09Tests();
        batchTests();
        System.out.println("Passed " + (count+1) + " tests");
    }
}
