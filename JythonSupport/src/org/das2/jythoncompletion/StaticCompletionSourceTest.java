package org.das2.jythoncompletion;
public class StaticCompletionSourceTest {
    public static void main(String[] args) throws Exception {
        StaticCompletionSource s = StaticCompletionSource.prepare("def f():\n    ds = getDataSet(uri)\n    ds.sl");
        if (s.line != 3 || !s.source.equals("def f():\n    ds = getDataSet(uri)\n    pass\n")) throw new AssertionError(s.source);
        s = StaticCompletionSource.prepare("def f(d):\n    d.\nf(1)\n", 16);
        if (!s.source.contains("f(1)")) throw new AssertionError(s.source);
        String multi = "def f(gr):\n    gr.setRenderingHint(a,\n        b)\n    gr.draw(path)\nf(g)\n";
        s = StaticCompletionSource.prepare(multi, multi.indexOf("setR") + 4);
        if (!s.source.equals("def f(gr):\n    pass\n\n    gr.draw(path)\nf(g)\n")) throw new AssertionError(s.source);
        String actual = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("completions-test-004.jy")), java.nio.charset.StandardCharsets.UTF_8);
        int first = actual.indexOf("gr.setRenderingHint");
        int second = actual.indexOf("gr.setRenderingHint", first + 1);
        for (int at : new int[]{first, second}) {
            s = StaticCompletionSource.prepare(actual, at + "gr.setR".length());
            String[] lines = s.source.split("\n", -1);
            if (!lines[s.line - 1].trim().equals("pass") || !s.source.contains("drawSquiggle(gr,Point(p1.x,p1.y)")) throw new AssertionError(s.source);
            if (s.line == 18 && !lines[18].trim().isEmpty()) throw new AssertionError(s.source);
            if (lines.length != actual.split("\n", -1).length) throw new AssertionError("line count");
        }
        System.out.println("OK");
    }
}
