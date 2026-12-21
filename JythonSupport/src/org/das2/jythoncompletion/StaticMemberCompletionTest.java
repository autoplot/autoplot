package org.das2.jythoncompletion;
public class StaticMemberCompletionTest {
    public static class Bean {
        public Bean() { throw new AssertionError("must not instantiate"); }
        public int getRange() { throw new AssertionError(); }
        public void setRange(int n) { throw new AssertionError(); }
        public void slice(int n) {}
        public void slice(int n, int m) {}
    }
    public static void main(String[] args) {
        check(StaticMemberCompletion.complete(Bean.class,"ra").stream().anyMatch(c->c.property && c.name.equals("range")));
        check(StaticMemberCompletion.complete(Bean.class,"sl").size()==2);
        check(StaticMemberCompletion.complete(Bean.class,"getR").size()==1);
        check(StaticMemberCompletion.complete(null,"").isEmpty());
        check(StaticMemberCompletion.complete(java.awt.Graphics.class,"setR").stream()
                .anyMatch(c -> c.name.equals("setRenderingHint")));
        check(StaticMemberCompletion.complete(java.awt.Graphics.class,"setClip").stream()
                .anyMatch(c -> c.name.equals("setClip")));
        System.out.println("OK");
    }
    static void check(boolean b) { if (!b) throw new AssertionError(); }
}
