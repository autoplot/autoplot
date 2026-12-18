package gov.nasa.gsfc.spdf.cdfj;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;
import java.time.*;
import java.time.format.*;
import java.lang.reflect.Array;
/** Pure Java reader for NASA CDF skeleton tables. */
public final class SkeletonCDF {
    private SkeletonCDF() {
    }
    /** Converts a skeleton without replacing an existing output.
     * @param skeleton input skeleton table
     * @param cdf output file, or null to use the header name
     * @throws IOException if parsing or writing fails
     */
    public static void convert(File skeleton, File cdf) throws IOException {
        convert(skeleton, cdf, false);
    }
    /** Converts a skeleton, optionally replacing the output.
     * @param skeleton input skeleton table
     * @param cdf output file, or null to use the header name
     * @param delete whether to replace an existing output
     * @throws IOException if parsing or writing fails
     */
    public static void convert(File skeleton, File cdf, boolean delete) throws IOException {
        Parser p = new Parser(skeleton);
        GenericWriter w = p.parse();
        if (cdf == null) cdf = new File(p.name.endsWith(".cdf") ? p.name : p.name + ".cdf");
        if (skeleton.getCanonicalFile().equals(cdf.getCanonicalFile())) throw new IOException("Input equals output");
        if (cdf.exists() && !delete) throw new IOException("Output exists: " + cdf);
        Path target = cdf.toPath().toAbsolutePath();
        Path tmp = Files.createTempFile(target.getParent(), "skeleton-", ".cdf");
        try {
            Files.delete(tmp);
            if (!w.write(tmp.toString(), false)) throw new IOException("CDF write failed");
            if (delete) Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            else Files.move(tmp, target);
        }
        finally {
            Files.deleteIfExists(tmp);
        }
    }
    /** Converts using filename strings.
     * @param skeleton input filename
     * @param cdf output filename, or null for the header name
     * @throws IOException if conversion fails
     */
    public static void skeletonCDF(String skeleton, String cdf) throws IOException {
        convert(new File(skeleton), cdf == null ? null : new File(cdf));
    }
    /** Parses without writing, for callers wishing to add RV data.
     * @param skeleton input skeleton table
     * @return populated writer
     * @throws IOException if parsing fails
     */
    public static GenericWriter parse(File skeleton) throws IOException {
        return new Parser(skeleton).parse();
    }
    /** Runs the command-line converter.
     * @param args skeleton filename and supported NASA-style options
     * @throws IOException if arguments or conversion are invalid
     */
    public static void main(String[] args) throws IOException {
        File in = null, out = null;
        boolean delete = false;
        for (int i = 0;i<args.length;i++) {
            String a = args[i];
            if (a.equalsIgnoreCase("-cdf")) {
                if (++i==args.length) throw new IOException("Missing -cdf argument");
                out = new File(args[i]);
            }
            else if (a.equalsIgnoreCase("-delete")) delete = true;
            else if (a.equalsIgnoreCase("-nodelete")) delete = false;
            else if (a.equalsIgnoreCase("-log") || a.equalsIgnoreCase("-nolog")) {
                /* accepted for command compatibility */
            }
            else if (a.startsWith("-")) throw new IOException("Unsupported option: "+a);
            else if (in==null) in = new File(a);
            else if (out==null) out = new File(a);
            else throw new IOException("Unexpected argument: "+a);
        }
        if (in==null) {
            System.out.println("skeletoncdf skeleton.skt [-cdf output.cdf] [-delete|-nodelete]");
            return;
        }
        convert(in, out, delete);
    }
    private static final class Token {
        final String s;
        final int line, col;
        final boolean quoted;
        Token(String s, int line, int col, boolean quoted) {
            this.s = s;
            this.line = line;
            this.col = col;
            this.quoted = quoted;
        }
    }
    private static final class Parser {
        final List<Token> ts = new ArrayList<>();
        int pos;
        String name;
        boolean row;
        String encoding;
        GenericWriter w;
        int[] rdims;
        final Set<String> globals = new HashSet<>(), attrs = new HashSet<>();
        Parser(File f) throws IOException {
            String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            int i = 0, line = 1, col = 1;
            while (i<s.length()) {
                char c = s.charAt(i);
                int start = i, l = line, k = col;
                if (c=='\n') {
                    i++;
                    line++;
                    col = 1;
                    continue;
                }
                if (Character.isWhitespace(c)||c=='\ufeff') {
                    i++;
                    col++;
                    continue;
                }
                if (c=='!') {
                    while (i<s.length()&&s.charAt(i)!='\n') {
                        i++;
                        col++;
                    }
                    continue;
                }
                boolean q = c=='"'||c=='\'';
                if (q) {
                    i++;
                    while (i<s.length()&&s.charAt(i)!=c&&s.charAt(i)!='\n')i++;
                    if (i==s.length()||s.charAt(i)!=c)throw new IOException("Unclosed string at "+l+":"+k);
                    i++;
                }
                else if ("{}[],:=".indexOf(c)>=0 || (c=='.'&&(i+1==s.length()||!Character.isDigit(s.charAt(i+1))))) i++;
                else {
                    while (i<s.length()&&!Character.isWhitespace(s.charAt(i))&&"{}[],:=!\"'".indexOf(s.charAt(i))<0)i++;
                }
                ts.add(new Token(q?s.substring(start+1, i-1):s.substring(start, i), l, k, q));
                col+=i-start;
            }
            ts.add(new Token("<EOF>", line, col, false));
        }
        Token peek() {
            return ts.get(pos);
        }
        boolean is(String s) {
            return !peek().quoted&&peek().s.equalsIgnoreCase(s);
        }
        boolean eat(String s) {
            if (is(s)) {
                pos++;
                return true;
            }
            return false;
        }
        String next() throws IOException {
            if (is("<EOF>"))throw error("Unexpected end of file");
            return ts.get(pos++).s;
        }
        String quoted() throws IOException {
            if (!peek().quoted)throw error("Expected quoted name or string");
            return next();
        }
        void expect(String s)throws IOException {
            if (!eat(s))throw error("Expected "+s+", found "+peek().s);
        }
        IOException error(String s) {
            return new IOException("Line "+peek().line+", column "+peek().col+": "+s);
        }
        int integer()throws IOException {
            return Integer.parseInt(next());
        }
        boolean variance()throws IOException {
            if (eat("T"))return true;
            if (eat("F"))return false;
            throw error("Expected T or F");
        }
        void section(String a, String b)throws IOException {
            if (!eat(a))expect(b);
        }
        GenericWriter parse() throws IOException {
            try {
                expect("#header");
                expect("CDF");
                expect("NAME");
                expect(":");
                name = next();
                expect("DATA");
                expect("ENCODING");
                expect(":");
                encoding = next();
                expect("MAJORITY");
                expect(":");
                if (eat("ROW"))row = true;
                else expect("COLUMN");
                if (eat("FORMAT")) {
                    expect(":");
                    expect("SINGLE");
                }
                for (int i = 0;i<4;i++)next();
                int n = integer();
                if (n<0||n>10)throw error("Invalid dimension count");
                rdims = new int[n];
                for (int i = 0;i<n;i++)rdims[i] = integer();
                w = new SkeletonWriter(row, encoding);
                section("#GLOBALattributes","#gAttributes");
                while (peek().quoted) {
                    String a = quoted();
                    declare(a, true);
                    if (eat("."))continue;
                    do {
                        int index = integer()-1;
                        if (index<0)throw error("Entry numbers start at 1");
                        expect(":");
                        CDFDataType t = type();
                        Object v = value(t, braces());
                        Vector<AEDR> es = w.attributeEntries.get(a);
                        for (AEDR e:es)if (e.getNum()==index)throw error("Duplicate global entry");
                        w.addGlobalAttributeEntry(a, t, v);
                        es.get(es.size()-1).setNum(index);
                        ADR adr = w.attributes.get(a);
                        int max = -1;
                        for (AEDR e:es)max = Math.max(max, e.getNum());
                        adr.mAXgrEntry = max;
                    }
                    while (!eat("."));
                }
                section("#VARIABLEattributes","#vAttributes");
                while (peek().quoted)declare(quoted(), false);
                section("#variables","#rVariables");
                while (peek().quoted)variable(false);
                if (eat("#zVariables"))while (peek().quoted)variable(true);
                expect("#end");
                if (!is("<EOF>"))throw error("Unexpected content after #end");
                return w;
            }
            catch (IOException e) {
                throw e;
            }
            catch (Exception e) {
                throw error(e.toString());
            }
        }
        void declare(String a, boolean global)throws IOException {
            if (! (global?globals:attrs).add(a)||w.attributes.containsKey(a))throw error("Duplicate attribute "+a);
            w.getAttribute(a, global);
            w.attributeEntries.put(a, new Vector<AEDR>());
        }
        CDFDataType type()throws IOException {
            String s = next().toUpperCase(Locale.ROOT);
            if (!s.startsWith("CDF_"))throw error("Expected CDF type");
            s = s.substring(4);
            switch (s) {
                case "BYTE":s = "INT1";
                break;
                case "FLOAT":s = "FLOAT_ALIAS";
                break;
                case "DOUBLE":s = "DOUBLE_ALIAS";
                break;
                case "REAL4":s = "FLOAT";
                break;
                case "REAL8":s = "DOUBLE";
                break;
                case "UCHAR":s = "CHAR";
                break;
                case "TIME_TT2000":s = "TT2000";
                break;
            }
            try {
                return (CDFDataType)CDFDataType.class.getField(s).get(null);
            }
            catch (Exception e) {
                throw error("Unsupported type "+s);
            }
        }
        List<Token> braces()throws IOException {
            expect("{");
            List<Token> v = new ArrayList<>();
            while (!eat("}")) {
                if (is("<EOF>"))throw error("Unclosed value");
                v.add(ts.get(pos++));
            }
            return v;
        }
        Object value(CDFDataType t, List<Token> tokens)throws IOException {
            if (t==CDFDataType.CHAR) {
                StringBuilder b = new StringBuilder();
                for (Token x:tokens) {
                    if (x.quoted)b.append(x.s);
                    else if (!x.s.equals("-"))throw error("Expected string");
                }
                return b.toString();
            }
            List<String> parts = new ArrayList<>();
            StringBuilder b = new StringBuilder();
            boolean time = t==CDFDataType.EPOCH||t==CDFDataType.EPOCH16||t==CDFDataType.TT2000;
            for (Token x:tokens) {
                if (x.s.equals(",")) {
                    if (b.length()>0) {
                        parts.add(b.toString());
                        b.setLength(0);
                    }
                }
                else if (time) {
                    if (b.length()>0&&x.s.matches("\\d{2}-[A-Za-z]{3}-\\d{4}.*")) {
                        parts.add(b.toString());
                        b.setLength(0);
                    }
                    if (b.length()>0&&x.s.matches("\\d{2}")&&b.toString().matches(".*\\d{4}$"))b.append(' ');
                    b.append(x.s);
                }
                else parts.add(x.s);
            }
            if (b.length()>0)parts.add(b.toString());
            int code = t.getValue();
            Class<?> cl = code==1?byte.class:code==2||code==11?short.class:code==4||code==12?int.class:code==8||code==14||code==33?long.class:(code==21||code==44)?float.class:double.class;
            Object a = Array.newInstance(cl, parts.size()*(code==32?2:1));
            int i = 0;
            for (String s:parts) {
                if (time&&s.contains("-")&&!s.matches("[-+]?\\d+(\\.\\d+)?([eE][-+]?\\d+)?")) {
                    if (code==33) {
                        Array.setLong(a, i++, tt(s));
                        continue;
                    }
                    double[] d = epoch(s, code);
                    for (double x:d)Array.setDouble(a, i++, x);
                    continue;
                }
                if (code==32)throw error("Numeric EPOCH16 pairs not supported");
                if (cl==double.class)Array.setDouble(a, i++, Double.parseDouble(s));
                else if (cl==float.class)Array.setFloat(a, i++, Float.parseFloat(s));
                else {
                    long v = Long.parseLong(s);
                    long min = code==1?-128:code==2?-32768:code==4?Integer.MIN_VALUE:code==8||code==33?Long.MIN_VALUE:0;
                    long max = code==1?127:code==2?32767:code==4?Integer.MAX_VALUE:code==11?255:code==12?65535:code==14?4294967295L:Long.MAX_VALUE;
                    if (v<min||v>max)throw error("Integer out of range: "+s);
                    if (cl==byte.class)Array.setByte(a, i++, (byte)v);
                    else if (cl==short.class)Array.setShort(a, i++, (short)v);
                    else if (cl==int.class)Array.setInt(a, i++, (int)v);
                    else Array.setLong(a, i++, v);
                }
            }
            return a;
        }
        long tt(String s)throws IOException {
            try {
                String x = s.replace(" ","T");
                int dot = x.indexOf('.');
                String f = dot<0?"":x.substring(dot+1).replace(".","").replace("Z","");
                String base = dot<0?x.replace("Z",""):x.substring(0, dot);
                String[] p = base.split("T");
                LocalDate d = LocalDate.parse(p[0]);
                String[] h = p[1].split(":");
                String frac = (f+"000000000").substring(0, 9);
                int[] a =  {
                    d.getYear(), d.getMonthValue(), d.getDayOfMonth(), Integer.parseInt(h[0]), Integer.parseInt(h[1]), Integer.parseInt(h[2]), Integer.parseInt(frac.substring(0, 3)), Integer.parseInt(frac.substring(3, 6)), Integer.parseInt(frac.substring(6, 9))
                };
                return TimeUtil.tt2000(a);
            }
            catch (Throwable e) {
                throw error("Invalid TT2000: "+s);
            }
        }
        double[] epoch(String s, int code)throws IOException {
            try {
                String x = s.replace(" ","T");
                Matcher m = Pattern.compile("(\\d{2}-[A-Za-z]{3}-\\d{4})T?(\\d{2}:\\d{2}:\\d{2})(?:\\.(.*))?").matcher(x);
                if (m.matches()) {
                    LocalDate d = LocalDate.parse(m.group(1), DateTimeFormatter.ofPattern("dd-MMM-uuuu", Locale.US));
                    x = d+"T"+m.group(2)+(m.group(3)==null?"":"."+m.group(3));
                }
                int dot = x.indexOf('.');
                String fraction = dot<0?"":x.substring(dot+1).replace(".","").replace("Z","");
                String base = dot<0?x.replace("Z",""):x.substring(0, dot);
                LocalDateTime dt = LocalDateTime.parse(base);
                long sec = dt.toEpochSecond(ZoneOffset.UTC)+62167219200L;
                double f = Double.parseDouble("0."+(fraction.isEmpty()?"0":fraction));
                return code==32?new double[] {
                    sec, Math.round(f*1e12)
                }
                :new double[] {
                    sec*1000.0+Math.round(f*1000)
                };
            }
            catch (Exception e) {
                throw error("Invalid epoch: "+s);
            }
        }
        void variable(boolean z)throws Exception {
            String a = quoted();
            CDFDataType t = type();
            int size = integer();
            if (size<1||(t!=CDFDataType.CHAR&&size!=1))throw error("Unsupported element count");
            int[] dims = rdims;
            if (z) {
                int n = integer();
                if (n<0||n>10)throw error("Invalid dimensions");
                dims = new int[n];
                for (int i = 0;i<n;i++)dims[i] = integer();
            }
            else throw error("rVariables cannot be preserved by cdfj");
            boolean rv = variance();
            boolean[] vary = new boolean[dims.length];
            int count = 1;
            for (int i = 0;i<dims.length;i++) {
                vary[i] = variance();
                if (dims[i]<1)throw error("Invalid dimension");
                if (vary[i])count = Math.multiplyExact(count, dims[i]);
            }
            boolean compressed = false;
            SparseRecordOption sparse = SparseRecordOption.NONE;
            Object pad = null;
            while (is("VAR_COMPRESSION")||is("VAR_SPARSERECORDS")||is("VAR_PADVALUE")) {
                String k = next().toUpperCase(Locale.ROOT);
                expect(":");
                if (k.equals("VAR_COMPRESSION")) {
                    String s = next();
                    if (s.toUpperCase(Locale.ROOT).startsWith("GZIP."))compressed = true;
                    else if (!s.equalsIgnoreCase("None"))throw error("Unsupported compression "+s);
                }
                else if (k.equals("VAR_SPARSERECORDS")) {
                    String s = next();
                    if (s.equalsIgnoreCase("sRecords.PAD"))sparse = SparseRecordOption.PADDED;
                    else if (s.equalsIgnoreCase("sRecords.PREV"))sparse = SparseRecordOption.PREVIOUS;
                    else if (!s.equalsIgnoreCase("None"))throw error("Unknown sparse mode");
                }
                else {
                    Object v = value(t, is("{")?braces():Collections.singletonList(ts.get(pos++)));
                    pad = v instanceof String?new String[] {
                        (String)v
                    }
                    :v;
                    if (t==CDFDataType.EPOCH16)throw error("EPOCH16 pad unsupported");
                }
            }
            w.defineVariable(a, t, dims, vary, rv, compressed, pad, size, sparse);
            if (pad == null) SkeletonWriter.defaultPad(w.variableDescriptors.get(a));
            while (!eat(".")) {
                String attr = quoted();
                if (!attrs.contains(attr))throw error("Undeclared variable attribute "+attr);
                if (!w.findVariableAttributeEntries(a, attr).isEmpty())throw error("Duplicate variable attribute "+attr);
                CDFDataType at = type();
                w.addVariableAttributeEntry(a, attr, at, value(at, braces()));
            }
            Map<Integer, Map<Integer, Object>> records = new TreeMap<>();
            while (!peek().quoted&&!peek().s.startsWith("#")&&!is("<EOF>")) {
                int rec = 0;
                if (!is("[")) {
                    rec = integer()-1;
                    expect(":");
                }
                if (rec<0||(!rv&&rec!=0))throw error("Invalid record index");
                expect("[");
                int idx = 0, mult = 1;
                int[] ix = new int[dims.length];
                for (int i = 0;i<dims.length;i++) {
                    if (i>0)expect(",");
                    ix[i] = integer()-1;
                    if (ix[i]<0||ix[i]>=dims[i])throw error("Invalid dimension index");
                }
                expect("]");
                expect("=");
                for (int j = 0;j<dims.length;j++) {
                    int i = row?dims.length-1-j:j;
                    if (vary[i]) {
                        idx+=ix[i]*mult;
                        mult*=dims[i];
                    }
                }
                List<Token> val;
                if (is("{"))val = braces();
                else {
                    val = new ArrayList<>();
                    int l = peek().line;
                    do {
                        val.add(ts.get(pos++));
                    }
                    while ((t==CDFDataType.EPOCH||t==CDFDataType.EPOCH16||t==CDFDataType.TT2000)&&peek().line==l&&!peek().s.startsWith("#")&&!peek().quoted&&!is("<EOF>"));
                }
                Object v = value(t, val);
                Map<Integer, Object> cells = records.computeIfAbsent(rec, k->new TreeMap<>());
                if (cells.put(idx, v)!=null)throw error("Duplicate data cell");
            }
            for (Map.Entry<Integer, Map<Integer, Object>> e:records.entrySet()) {
                Map<Integer, Object> cells = e.getValue();
                if (cells.size()!=count)throw error("Incomplete record for "+a+" (all varying cells required)");
                Object sample = cells.get(0);
                int width = t==CDFDataType.EPOCH16?2:1;
                Object data = Array.newInstance(sample instanceof String?String.class:sample.getClass().getComponentType(), count*width);
                for (int i = 0;i<count;i++) {
                    Object v = cells.get(i);
                    if (v instanceof String)Array.set(data, i, v);
                    else {
                        if (Array.getLength(v)!=width)throw error("Expected one cell value");
                        System.arraycopy(v, 0, data, i*width, width);
                    }
                }
                w.addOneD(a, data, new int[] {
                    e.getKey(), e.getKey()
                });
            }
        }
    }
}
