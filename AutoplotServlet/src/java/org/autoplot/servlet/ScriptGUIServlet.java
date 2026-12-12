
package org.autoplot.servlet;

import java.awt.Color;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.lang.reflect.Array;
import java.net.UnknownHostException;
import java.nio.file.Paths;
import java.util.Date;
import java.util.concurrent.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.TreeMap;
import java.util.UUID;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.imageio.ImageIO;
import javax.servlet.ServletConfig;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.autoplot.ApplicationModel;
import org.autoplot.JythonUtil;
import org.autoplot.ScriptContext2023;
import org.autoplot.datasource.DataSetURI;
import org.autoplot.datasource.DataSourceUtil;
import org.autoplot.datasource.URISplit;
import org.autoplot.dom.Application;
import org.autoplot.jythonsupport.JythonRefactory;
import org.autoplot.jythonsupport.Param;
import org.autoplot.scriptconsole.DumpRteExceptionHandler;
import org.autoplot.scriptconsole.LoggingOutputStream;
import org.das2.datum.Datum;
import org.das2.datum.TimeParser;
import org.das2.datum.TimeUtil;
import org.das2.datum.Units;
import org.das2.graph.DasCanvas;
import org.das2.util.DasPNGConstants;
import org.das2.util.DasPNGEncoder;
import org.das2.util.FileUtil;
import org.das2.util.awt.GraphicsOutput;
import org.das2.util.monitor.NullProgressMonitor;
import org.python.core.PySystemState;
import org.python.util.PythonInterpreter;

/**
 * Run a script on the server side, and produce a client-side GUI for the 
 * getParam calls.
 * Note this has logging installed which is set up in code, which is bad practice.  This should be 
 * removed should this be used in production!
 * @author jbf
 */
public class ScriptGUIServlet extends HttpServlet {

    private final ScriptJobManager jobs = new ScriptJobManager();

    @Override
    public void destroy() {
        jobs.close();
        super.destroy();
    }

    private static String encode(String s) throws IOException {
        return java.net.URLEncoder.encode(s, "UTF-8");
    }

    private static String productKey(Map<String,String> params) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Entry<String,String> e : new TreeMap<>(params).entrySet()) {
                digest.update((encode(e.getKey()) + "=" + encode(e.getValue()) + "&").getBytes(StandardCharsets.UTF_8));
            }
            StringBuilder b = new StringBuilder();
            for (byte v : digest.digest()) {
                b.append(String.format("%02x", v & 255));
            }
            return b.toString();
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IOException(ex);
        }
    }

    static final Logger logger= Logger.getLogger("autoplot.servlet.scriptgui");
    
    static final Logger timelogger;

    /**
     * milliseconds within which script must run
     */
    private static final int TIMEOUT_SCRIPT = 50000;
    
    static {
        timelogger= Logger.getLogger("autoplot.servlet.script.gui.timing");
        timelogger.setLevel(Level.FINE);
        try {
            // %h is user.home
            String home= System.getProperty("user.home"); //TODO: verify this new code which makes the log directory
            File hf= Paths.get( home, "log", "tomcat" ).toFile();
            if ( !hf.exists() ) {
                if ( !hf.mkdirs() ) {
                    throw new IOException("Unable to make log directory: "+hf);
                }
            }
            final Handler h= new FileHandler( "%h/log/tomcat/scriptGuiTiming.%g.log" ) {
                @Override
                public synchronized void publish(LogRecord record) {
                    super.publish(record);
                    flush();
                }
            };
            Formatter f= new Formatter() {
                @Override
                public String format(LogRecord record) {
                    String msg= formatMessage(record);
                    return Units.t1970.createDatum(record.getMillis()).toString() + ":" + msg + "\n";
                }
            };
            h.setFormatter( f );
            timelogger.addHandler(h);
        } catch (IOException | SecurityException ex) {
            Logger.getLogger(ScriptGUIServlet.class.getName()).log(Level.SEVERE, null, ex);
        }
        
    }
    private volatile ServerReadiness readiness;

    @Override
    public void init(ServletConfig config) throws ServletException {
        System.setProperty("java.awt.headless", "true");
        super.init(config);
        readiness = checkReadiness(); 
    }
    
    
    /** Keep detailed paths and errors in administrator-accessible server files. */
    private ServerReadiness checkReadiness() {
        ServerReadiness r = new ServerReadiness();
        r.note("Java: " + System.getProperty("java.version"));
        r.note("User home: " + System.getProperty("user.home"));
        r.note("Maximum heap bytes: " + Runtime.getRuntime().maxMemory());
        r.check("Autoplot directories", () -> {
            File home = ServletUtil.getServletHome();
            r.directory(home.toPath());
            r.directory(new File(home, "key").toPath());
            r.directory(new File(home, "log").toPath());
        });
        r.check("Temporary directory", () -> r.directory(Paths.get(System.getProperty("java.io.tmpdir"))));
        r.check("Timing log directory", () -> r.directory(Paths.get(System.getProperty("user.home"), "log", "tomcat")));
        r.check("Headless graphics and PNG encoder", () -> {
            if (!java.awt.GraphicsEnvironment.isHeadless()) throw new IOException("JVM is not headless");
            BufferedImage image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = image.createGraphics();
            try { g.drawString("Autoplot", 1, 16); } finally { g.dispose(); }
            new DasPNGEncoder().write(image, new java.io.ByteArrayOutputStream());
        });
        for (String name : new String[]{"org.autoplot.ApplicationModel", "org.python.util.PythonInterpreter", "org.autoplot.jythonsupport.JythonUtil"}) {
            r.check("Class " + name, () -> Class.forName(name, false, getClass().getClassLoader()));
        }
        for (String name : new String[]{"ScriptGUIServlet.js", "ScriptParameterEditor.js", "ScriptGUIServlet.css"}) {
            r.check("Web resource " + name, () -> {
                try (InputStream in = getServletContext().getResourceAsStream("/" + name)) {
                    if (in == null || in.read() == -1) throw new IOException("Missing or empty resource");
                }
            });
        }
        r.note(jobs.diagnostics(false));
        // Fall back to the JVM temporary directory if the normal log area is broken.
        boolean saved = false;
        for (int i = 0; i < 2 && !saved; i++) {
            try {
                java.nio.file.Path dir = i == 0 ? new File(ServletUtil.getServletHome(), "log").toPath()
                        : Paths.get(System.getProperty("java.io.tmpdir"));
                java.nio.file.Path file = Files.createTempFile(dir, "autoplot-readiness-", ".txt");
                Files.write(file, r.details().getBytes(StandardCharsets.UTF_8));
                logger.info("Readiness report " + r.id + ": " + file.toAbsolutePath());
                saved = true;
            } catch (Exception | LinkageError ex) {
                logger.log(Level.WARNING, "Cannot save readiness report " + r.id, ex);
            }
        }
        logger.log(r.ready() ? Level.INFO : Level.SEVERE, r.details());
        return r;
    }

    /**
     * write out the current canvas to stdout.  This is introduced to support servers.
     * TODO: this has issues with the size.  See writeToPng(filename).
     * @param dom
     * @param out the OutputStream accepting the data, which is not closed.
     * @throws java.io.IOException
     */
    private static void writeToPng( Application dom, String suri, BufferedImage orig, OutputStream out) throws IOException {
        dom.getController().getScriptContext().waitUntilIdle();

        DasCanvas c = dom.getController().getApplicationModel().getCanvas();
        int width= dom.getCanvases(0).getWidth();
        int height= dom.getCanvases(0).getHeight();

        BufferedImage image = c.getImage(width,height);

        if ( image.equals(orig) ) {
            BufferedImage im= new BufferedImage( 320, 200, BufferedImage.TYPE_INT_ARGB );
            Graphics g= im.getGraphics();
            g.setColor( Color.WHITE );
            g.fillRect( 0, 0, width, height );
            g.setColor( Color.GRAY );
            g.drawRect( 0, 0, width-1, height-1 );
            g.drawString( "(canvas not used)", 10, 100 );
            image= im;
        }
        
        DasPNGEncoder encoder = new DasPNGEncoder();
        encoder.addText(DasPNGConstants.KEYWORD_CREATION_TIME, new Date().toString());
        encoder.addText(DasPNGConstants.KEYWORD_SOFTWARE, "Autoplot" );
        encoder.addText(DasPNGConstants.KEYWORD_PLOT_INFO, c.getImageMetadata() ); 
        encoder.addText("ScriptURI",suri);

        encoder.write( image, out);

    }
    
    /**
     * Processes requests for both HTTP <code>GET</code> and <code>POST</code>
     * methods.
     *
     * @param request servlet request
     * @param response servlet response
     * @throws ServletException if a servlet-specific error occurs
     * @throws IOException if an I/O error occurs
     */
    protected void processRequest(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
 
        if (request.getParameter("diagnostics") != null) {
            response.setHeader("Cache-Control", "no-store");
            response.setContentType("text/plain;charset=UTF-8");
            // Detailed information is written to the server log only.
            response.getWriter().print(readiness.summary());
            response.getWriter().print(jobs.diagnostics(false));
            return;
        }
        if (!readiness.ready()) {
            response.setStatus(503);
            response.setHeader("Cache-Control", "no-store");
            response.setContentType("text/plain;charset=UTF-8");
            response.getWriter().println("Autoplot server is not ready. Contact the server administrator.");
            response.getWriter().print(readiness.summary());
            response.getWriter().println("Search the Tomcat log for the report ID to locate the detailed report.");
            return;
        }
        if (request.getParameter("rangeAction") != null) {
            ScriptParameterEditor.navigate(request, response);
            return;
        }

        String script= request.getParameter("script");
        
        if ( script==null ) {
            response.sendRedirect( "ScriptGUIServletPick" );
            return;
        }
        
        if ( !ServletUtil.isWhitelisted(script) ) {
            throw new IllegalArgumentException("script must come from whitelisted host, contact " +ServletUtil.getServletContact() 
                    + " to see if script could be run: "+script );
        }
        
        String mode;
        if ( request.getParameter("img")!=null ) {
            mode= "img";
        } else if ( "Print SVG".equals(request.getParameter("printsvg")) ) {
            mode= "svg";
        } else if ( "Print PDF".equals( request.getParameter("printpdf")) ) {
            mode= "pdf";
        } else if ( request.getParameter("text")!=null ) {
            mode= "text";
        } else {
            mode= "init";
        }
        
        long t0= System.currentTimeMillis();
        String key= request.getParameter("key");
        if ( key==null ) key="";
        if (!key.isEmpty() && !key.matches("[a-zA-Z0-9-]{1,100}")) {
            response.sendError(400);
            return;
        }
        if (request.getParameter("liveConsole") != null) {
            response.setContentType("text/plain;charset=UTF-8");
            response.setHeader("Cache-Control", "no-store");
            File f = getKeyFile(key, ".txt");
            if (!f.isFile()) f = getKeyFile(key, ".txt.t");
            if (f.isFile()) {
                try (java.io.RandomAccessFile in = new java.io.RandomAccessFile(f, "r")) {
                    long length = in.length();
                    in.seek(Math.max(0, length-65536));
                    byte[] bytes = new byte[(int)Math.min(length,65536)];
                    in.readFully(bytes);
                    response.getWriter().print(new String(bytes, StandardCharsets.UTF_8));
                }
            }
            return;
        }
        if (request.getParameter("progress") != null) {
            response.setContentType("text/plain;charset=UTF-8");
            response.setHeader("Cache-Control", "no-store");
            ScriptJobManager.Job job = jobs.get(key);
            if (job != null) response.getWriter().print(job.snapshot());
            else if (getKeyFile(key, ".png").isFile()) response.getWriter().print("ready|-1|0|Cached product");
            else response.sendError(404);
            return;
        }
        
        logger.log( Level.INFO, "enter ScriptGUIServlet: {0} {1}", new Object[] { mode, key } );
        
        Map params= request.getParameterMap();
        Map<String,String> ssparams= new LinkedHashMap<>();
        StringBuilder sbparams= new StringBuilder();
        for ( Object o: params.entrySet() ) {
            Entry e= (Entry)o;
            String value= Array.get(e.getValue(),0).toString();
            ssparams.put( e.getKey().toString(), value );
            if (!"recalculate".equals(e.getKey()) && !"key".equals(e.getKey())) sbparams.append("&").append(encode(e.getKey().toString())).append("=").append(encode(value));
        }
        String sparams= sbparams.toString();

        String scriptURI= script;
        
        URISplit split= URISplit.parse(script);
        String pwd= split.path;
        String name= split.file.substring(split.path.length());
                
        if (!mode.equals("img") && !mode.equals("text")) {
            File scriptFile= DataSetURI.getFile(script, new NullProgressMonitor());
            script= FileUtil.readFileToString(scriptFile);
        }            
        
        if ( request.getParameter("img")!=null ) {
            
            ScriptJobManager.Job imageJob = jobs.get(key);
            if (imageJob != null && !imageJob.done.isDone()) {
                response.setHeader("Retry-After", "2");
                response.sendError(503, "Plot not ready");
                return;
            }
            if (imageJob != null && imageJob.done.isCompletedExceptionally()) {
                response.sendError(500, "Script failed");
                return;
            }
            if (!getKeyFile(key, ".png").isFile()) {
                response.sendError(404, "Plot not found");
                return;
            }
            response.setContentType("image/png");
            writeOutputImage( key, response );

        } else if ( "Print SVG".equals( request.getParameter("printsvg") ) ) {
            String[] ss= new String[ssparams.size()];
            int i=0;
            for ( Entry<String,String> e: ssparams.entrySet() ) {
                ss[i] = e.getKey() + "=" + e.getValue();
                i++;
            }
            
            printScript( response, key, scriptURI, script, name, ss, pwd, "svg" );

        } else if ( "Print PDF".equals( request.getParameter("printpdf") ) ) {
            String[] ss= new String[ssparams.size()];
            int i=0;
            for ( Entry<String,String> e: ssparams.entrySet() ) {
                ss[i] = e.getKey() + "=" + e.getValue();
                i++;
            }
            
            printScript( response, key, scriptURI, script, name, ss, pwd, "pdf" );
            
            
        } else if ( request.getParameter("text")!=null ) {
            
            try {
                jobs.await(key, TIMEOUT_SCRIPT);
            } catch (IOException ex) {
                if (!getKeyFile(key, ".txt").isFile()) {
                    throw ex;
                }
            }
            response.setContentType("text/plain;charset=UTF-8");
            writeOutputText( key, response );
            
        } else {

            ssparams.remove("recalculate");
            ssparams.remove("key");
            String product = productKey(ssparams);
            final String source = script;
            final String[] args = ssparams.entrySet().stream().map(e -> e.getKey()+"="+e.getValue()).toArray(String[]::new);
            final String client = SecurityUtil.clientId(request);
            final String agent = request.getHeader("User-Agent");
            boolean force = "1".equals(request.getParameter("recalculate"));
            ScriptJobManager.Job job = jobs.submit(product, getKeyFile(product, ".latest"), force,
                execution -> {
                    startScript(execution.id, scriptURI, source, name, args, pwd, client, agent, execution);
                });
            key = job.id;
            writeParametersForm(key, response, pwd, script, ssparams, name, scriptURI, sparams);

        }
        
        logger.log( Level.INFO, "exit ScriptGUIServlet: {0} {1} {2}",
                new Object[] { mode, key, String.format("%.2f", (System.currentTimeMillis()-t0)/1000. ) } );
        
    }

    /**
     * park this thread and wait for the image to be output by the other thread.  
     * @param key
     * @param response
     * @throws IOException
     * @throws UnknownHostException 
     */
    private void writeOutputImage( String key, HttpServletResponse response ) throws IOException, UnknownHostException {
        
        File keyFile= getKeyFile( key,".png" );
        
        // To support load balancing, insert the actual host that resolved the request
        response.setHeader( "X-Served-By", java.net.InetAddress.getLocalHost().getCanonicalHostName() );
        response.setHeader( "X-ScriptGUIServlet-Key", key );
        
        try ( InputStream ins= new FileInputStream(keyFile); OutputStream out = response.getOutputStream() ) {
            byte[] buf= new byte[48000];
            int i;
            while ( (i=ins.read(buf))>-1 ) {
                out.write( buf, 0, i );
            }
        }
    }
    
    /**
     * park this thread and wait for the text to be output by the other thread.
     * @param key
     * @param response
     * @throws IOException
     * @throws UnknownHostException 
     */
    private void writeOutputText( String key, HttpServletResponse response ) throws IOException, UnknownHostException {
        
        File keyFile= getKeyFile( key,".txt" );
        
        long t0= System.currentTimeMillis();
        while ( !keyFile.exists() ) {
            if ( ( System.currentTimeMillis()-t0 )> TIMEOUT_SCRIPT ) {
                throw new IOException( String.format( "timeout, process takes longer than %d seconds", TIMEOUT_SCRIPT/1000 ) );
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException(ex);
            }
        }
        
        response.setHeader( "X-Served-By", java.net.InetAddress.getLocalHost().getCanonicalHostName() );
        response.setHeader( "X-ScriptGUIServlet-Key", key );
        
        try ( InputStream ins= new FileInputStream(keyFile); OutputStream out = response.getOutputStream() ) {
            byte[] buf= new byte[48000];
            int i;
            while ( (i=ins.read(buf))>-1 ) {
                out.write( buf, 0, i );
            }
        }
        
    }
            
    /**
     * copy of JythonUtil.runScript allows the stdout to be gathered.
     * @param dom
     * @param in
     * @param out
     * @param name
     * @param argv
     * @param pwd
     * @throws IOException 
     */
    private void runScript( Application dom, InputStream in, OutputStream out, String name, String[] argv, String pwd, NullProgressMonitor monitor ) 
            throws IOException {
        if ( argv==null ) argv= new String[] {};
        
        String[] pyInitArgv= new String[ argv.length+1 ];
        pyInitArgv[0]= name;
        System.arraycopy(argv, 0, pyInitArgv, 1, argv.length);
        
        PySystemState.initialize( PySystemState.getBaseProperties(), null, pyInitArgv ); 
                // legacy support sys.argv. now we use getParam
        
        PythonInterpreter interp = JythonUtil.createInterpreter(true, false, dom, monitor );
        if ( pwd!=null ) {
            pwd= URISplit.format( URISplit.parse(pwd) ); // sanity check against injections
            interp.set("PWD", pwd);// JythonRefactory okay
        }

        interp.exec("import autoplot2025 as autoplot");// JythonRefactory okay
        interp.setOut(out);
        
        int iargv=1;  // skip the zeroth one, it is the name of the script
        for (String s : argv ) {
            int ieq= s.indexOf('=');
            if ( ieq>0 ) {
                String snam= s.substring(0,ieq).trim();
                if ( DataSourceUtil.isJavaIdentifier(snam) ) {
                    String sval= s.substring(ieq+1).trim();
//                    if ( snam.equals("resourceURI") ) {  // check to see if pwd can be inserted
//                        URISplit split= URISplit.parse(sval);
//                        if ( split.path==null ) {
//                            sval= pwd + sval;
//                        }
//                    }
                    interp.set("_webParamValue", sval);
                    interp.exec("autoplot.params['" + snam + "']=_webParamValue");// JythonRefactory okay
                } else {
                    if ( snam.startsWith("-") ) {
                        System.err.println("\n!!! Script arguments should not start with -, they should be name=value");
                    }
                    System.err.println("bad parameter: "+ snam);
                }
            } else {
                interp.set("_webParamValue", s);
                interp.exec("autoplot.params['arg_" + iargv + "']=_webParamValue");// JythonRefactory okay
                iargv++;
            }
        }
        
        if ( name==null ) {
            interp.execfile(JythonRefactory.fixImports(in));
        } else {
            interp.execfile(JythonRefactory.fixImports(in,name),name);
        }

    }
    
    private File getKeyFile( String key, String ext ) {
        File keyhome=  new File( ServletUtil.getServletHome().getAbsolutePath(), "key" );
        if ( !keyhome.exists() ) {
            if ( !keyhome.mkdirs() && !keyhome.isDirectory() ) {
                throw new IllegalArgumentException("Unable to make key file folder");
            }
        }
        return new File( keyhome, key+ ext );
    }
    
    private void printScript( HttpServletResponse response, String key, String scriptURI, String script, 
            String name, String[] aaparams, String pwd, String format ) throws IOException {
        try {
            File scriptLogArea= new File( ServletUtil.getServletHome(), "log" );
            if ( !scriptLogArea.exists() ) {
                if ( !scriptLogArea.mkdirs() ) {
                    logger.warning("unable to make log area");
                }
            }
            File scriptLogFile= new File( scriptLogArea, "ScriptGUIServlet.log" );
            Datum n= TimeUtil.now();
            TimeParser tp= TimeParser.create( TimeParser.TIMEFORMAT_Z );
            String s= tp.format( n ) + "\t" + key + "\t" + scriptURI ;
            
            try ( PrintWriter w= new PrintWriter( new FileWriter( scriptLogFile, scriptLogFile.exists() ) ) ) {
                w.println(s);
            }
            
            if ( !"true".equals(System.getProperty("java.awt.headless")) ) {
                throw new IllegalArgumentException("java.awt.headless must be set to true");
            }
            
            org.autoplot.jythonsupport.JythonUtil.ScriptDescriptor sd0= 
                    org.autoplot.jythonsupport.JythonUtil.describeScript( null, script, null );
            aaparams= interpretAsParams( sd0, aaparams );
            
            logger.fine("add fonts, which must be done with headless mode");
            //System.getProperty("java.awt.headless");
            org.autoplot.Util.addFonts(); // PROBLEMS
            
            ApplicationModel model = new ApplicationModel();
            model.setExceptionHandler( new DumpRteExceptionHandler() );
            model.addDasPeersToAppAndWait();
            Application dom= model.getDom();
            
            logger.log(Level.FINE, "dom: {0}", dom);
            logger.log(Level.FINE, "dom options: {0}", dom.getOptions());
            
            dom.getOptions().setAutolayout(false);
            
            PythonInterpreter interp = JythonUtil.createInterpreter( true, true );
            interp.set("java",null);
            interp.set("org",null);
            interp.set("getFile",null);
            interp.set("dom",dom);
            interp.set("downloadResourceAsTempFile",null);
            
            LoggingOutputStream los1= new LoggingOutputStream( Logger.getLogger("autoplot.servlet.scriptservlet"), Level.INFO );
            interp.setOut( los1 );
            
            script= JythonRefactory.fixImports(script);
            
            ScriptContext2023 scriptContext= dom.getController().getScriptContext();
            scriptContext.setApplicationModel(model); // why must I do this???
            
            script= "def showMessageDialog(msg): \n    pass\n" + script;
            
            long t0= System.currentTimeMillis();
            timelogger.log(Level.FINE, "begin runScript {0}", name);
            
            File consoleKeyFile= getKeyFile( key, ".txt.t" );
                        
            try ( OutputStream baos= new FileOutputStream( consoleKeyFile, true ) ) {
                runScript( dom,
                        new ByteArrayInputStream(script.getBytes("UTF-8")),
                        baos,
                        name,
                        aaparams,
                        pwd, new NullProgressMonitor() );
            } catch ( Exception ex ) {
                try ( PrintWriter write= new PrintWriter( new FileWriter( consoleKeyFile, true ) ) ) {
                    ex.printStackTrace(write);
                }
            }
            
            long elapsedTime= System.currentTimeMillis()-t0;
            timelogger.log(Level.FINE, "end printScript {0} ({1}ms)", new Object[]{name, elapsedTime });
            
            scriptContext.waitUntilIdle();
            
            if ( format.equals("svg") ) {
                Class goClass = Class.forName("org.das2.util.awt.SvgGraphicsOutput");
                GraphicsOutput go = (GraphicsOutput) goClass.newInstance();
                
                DasCanvas c = dom.getController().getApplicationModel().getCanvas();

                c.writeToGraphicsOutput( response.getOutputStream(), go );
                
            } else {
                Class goClass = Class.forName( "org.das2.util.awt.PdfGraphicsOutput" );
                GraphicsOutput go = (GraphicsOutput) goClass.newInstance();
                
                DasCanvas c = dom.getController().getApplicationModel().getCanvas();

                c.writeToGraphicsOutput( response.getOutputStream(), go );
                
            }
            
            
        } catch (InstantiationException ex) {
            Logger.getLogger(ScriptGUIServlet.class.getName()).log(Level.SEVERE, null, ex);
        } catch (IllegalAccessException ex) {
            Logger.getLogger(ScriptGUIServlet.class.getName()).log(Level.SEVERE, null, ex);
        } catch (ClassNotFoundException ex) {
            Logger.getLogger(ScriptGUIServlet.class.getName()).log(Level.SEVERE, null, ex);
        }
        
    }
    
    private void startScript( String key, String scriptURI, String script, String name, String[] aaparams, String pwd, String client, String agent, ScriptJobManager.Job job) throws IOException {
        
        File scriptLogArea= new File( ServletUtil.getServletHome(), "log" );
        if ( !scriptLogArea.exists() ) {
            if ( !scriptLogArea.mkdirs() ) {
                logger.warning("unable to make log area");
            }
        }            
        File scriptLogFile= new File( scriptLogArea, "ScriptGUIServlet.log" );
        Datum n= TimeUtil.now();
        TimeParser tp= TimeParser.create( TimeParser.TIMEFORMAT_Z );
        String s= tp.format( n ) + "\t" + key + "\t" + scriptURI ;

        try ( PrintWriter w= new PrintWriter( new FileWriter( scriptLogFile, scriptLogFile.exists() ) ) ) {
            w.println(s);
        }
        
        if ( !"true".equals(System.getProperty("java.awt.headless")) ) {
            throw new IllegalArgumentException("java.awt.headless must be set to true");
        }
        
        logger.fine("add fonts, which must be done with headless mode");
        //System.getProperty("java.awt.headless");
        org.autoplot.Util.addFonts(); // PROBLEMS
        
        ApplicationModel model = new ApplicationModel();
        model.setExceptionHandler( new DumpRteExceptionHandler() );
        model.addDasPeersToAppAndWait();
        Application dom= model.getDom();
        
        logger.log(Level.FINE, "dom: {0}", dom);
        logger.log(Level.FINE, "dom options: {0}", dom.getOptions());
        
        dom.getOptions().setAutolayout(false);
        
        ScriptContext2023 scriptContext= new ScriptContext2023();
        dom.getController().setScriptContext( scriptContext );
        
        if ( !scriptContext.isModelInitialized() ) {
            scriptContext.setApplicationModel(model);
        }
        //PythonInterpreter interp = JythonUtil.createInterpreter( true, true );
        //interp.set("java",null);
        //interp.set("org",null);
        //interp.set("getFile",null);
        //interp.set("dom",dom);
        //interp.set("downloadResourceAsTempFile",null);
        
        //LoggingOutputStream los1= new LoggingOutputStream( Logger.getLogger("autoplot.servlet.scriptservlet"), Level.INFO );
        //interp.setOut( los1 );
                        
        script= JythonRefactory.fixImports(script);
        
        
        script= "def showMessageDialog(msg): \n    pass\n" + script;
        
        long t0= System.currentTimeMillis();
        timelogger.log(Level.FINE, "begin runScript {0}", name);
        
        File consoleKeyFile= getKeyFile( key, ".txt.t" );
        
        DasCanvas c = dom.getController().getApplicationModel().getCanvas();
        int width= dom.getCanvases(0).getWidth();
        int height= dom.getCanvases(0).getHeight();

        BufferedImage baseImage = c.getImage(width,height);
        
        job.phase = "executing";
        boolean success= false;
        
        try ( OutputStream baos= new FileOutputStream( consoleKeyFile, true ) ) {
            baos.write( ("running script..."+name+"\n").getBytes() );
            runScript( dom,
                new ByteArrayInputStream(script.getBytes("UTF-8")),
                baos,
                name,
                aaparams,
                pwd, job.monitor );
            success= true;
        } catch ( Exception ex ) {
            try ( PrintWriter write= new PrintWriter( new FileWriter( consoleKeyFile, true ) ) ) {
                ex.printStackTrace(write);
            }
        }

        if ( success ) {
            job.phase = "rendering";
            job.status("running", "Rendering plot");
            File imageKeyFile =  getKeyFile( key, ".png.t" );
            try ( FileOutputStream out= new FileOutputStream( imageKeyFile, false ) ) {
                Map<String,Object> params= new LinkedHashMap<>();
                for ( int i=0; i<aaparams.length; i++ ) {
                    String p= aaparams[i];
                    if ( p.startsWith("script=") ) continue;
                    int ieq= p.indexOf("=");
                    if ( ieq>-1 ) params.put( p.substring(0,ieq), p.substring(ieq+1) );
                }
                String suri= URISplit.format( "script", scriptURI, params );
                writeToPng(dom, suri, baseImage, out );
            }
            if ( !imageKeyFile.renameTo( getKeyFile( key, ".png" ) ) ) {
                throw new IllegalArgumentException("unable to rename file (.png)");
            }
            if ( !consoleKeyFile.renameTo( getKeyFile( key, ".txt" ) ) ) {
                throw new IllegalArgumentException("unable to rename file (.txt)");
            }
            
        } else {
            Files.deleteIfExists(getKeyFile(key, ".png.t").toPath());
            Files.move(consoleKeyFile.toPath(), getKeyFile(key, ".txt").toPath(), StandardCopyOption.REPLACE_EXISTING);
            throw new IOException("Script failed; see console output");
        }
        
        long elapsedTime= System.currentTimeMillis()-t0;
        File keyLogFile= getKeyFile( key, ".stats" );
        try ( PrintStream outs= new PrintStream( new FileOutputStream( keyLogFile ) ) ) {
            outs.println( "ExecutionTimeMs: "+ elapsedTime );
            outs.println( "Script: "+ scriptURI + "?"+ String.join("&", aaparams) );
            outs.println( "ClientId: "+ client );
            outs.println( "UserAgent: " + agent );
        }
        
        timelogger.log(Level.FINE, "end runScript {0} ({1}ms)", new Object[]{name, elapsedTime });
        
    }
    
    private static boolean isBoolean( Param p ) {
        if ( p.enums==null || p.enums.size()!=2 ) return false;
        if ( p.type=='A' && p.enums.size()==2 && p.enums.contains("T") && p.enums.contains("F") ) return true;
        if ( p.type=='F' && p.enums.size()==2 && p.enums.contains(0) && p.enums.contains(1) ) return true;
        return false;
    }

    /** Normalize legacy checkbox URLs without changing explicit values. */
    static String normalizeCheckboxValue(Param parameter, String value) {
        if (value == null || !isBoolean(parameter)) {
            return value;
        }
        if ("on".equals(value)) {
            return parameter.type == 'F' ? "1" : "T";
        }
        if ("off".equals(value)) {
            return parameter.type == 'F' ? "0" : "F";
        }
        return value;
    }

    /** Prepare the parameter values used to describe the script. */
    private static Map<String, Object> interpretAsParams(
            org.autoplot.jythonsupport.JythonUtil.ScriptDescriptor descriptor,
            Map<String, String> parameters) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Param parameter : descriptor.getParams()) {
            String value = normalizeCheckboxValue(parameter, parameters.get(parameter.name));
            if (value != null) {
                parameters.put(parameter.name, value);
                result.put(parameter.name, value);
            }
        }
        return result;
    }

    /** Apply the same normalization before executing the script. */
    private static String[] interpretAsParams(
            org.autoplot.jythonsupport.JythonUtil.ScriptDescriptor descriptor,
            String[] arguments) {
        for (int i = 0; i < arguments.length; i++) {
            int equals = arguments[i].indexOf('=');
            if (equals < 0) {
                continue;
            }
            String name = arguments[i].substring(0, equals);
            String value = arguments[i].substring(equals + 1);
            for (Param parameter : descriptor.getParams()) {
                if (parameter.name.equals(name)) {
                    arguments[i] = name + "=" + normalizeCheckboxValue(parameter, value);
                    break;
                }
            }
        }
        return arguments;
    }

    private void writeParametersForm( String key, HttpServletResponse response, 
            String pwd, 
            String script, 
            Map<String, String> ssparams, 
            String name, 
            String scriptURI, 
            String sparams) throws IOException {
        response.setContentType("text/html;charset=UTF-8");
                
        Map<String,Object> env= new HashMap<>();
        env.put( "PWD", pwd );
        
        long t0= System.currentTimeMillis();
        timelogger.log(Level.FINE, "begin describeScript {0}", name);
        org.autoplot.jythonsupport.JythonUtil.ScriptDescriptor sd0= 
            org.autoplot.jythonsupport.JythonUtil.describeScript( env, script, null );
        
        Map<String,Object> params= interpretAsParams( sd0, ssparams );
        
        org.autoplot.jythonsupport.JythonUtil.ScriptDescriptor sd= 
            org.autoplot.jythonsupport.JythonUtil.describeScript( env, script, ssparams );
        timelogger.log(Level.FINE, "end describeScript {0} ({1}ms)", new Object[]{name, System.currentTimeMillis()-t0});
        
        String uri= URISplit.format( "vap+jy", scriptURI, params );

        // Prefer the title discovered with the current parameters, then the
        // title discovered with defaults.  Keep the full URL in the footer.
        String pageTitle = sd.getTitle();
        if (pageTitle == null || pageTitle.trim().isEmpty()) {
            pageTitle = sd0.getTitle();
        }
        if (pageTitle == null || pageTitle.trim().isEmpty()) {
            pageTitle = name;
        }
        String escapedTitle = pageTitle.replace("&", "&amp;")
                .replace("<", "&lt;").replace(">", "&gt;");
                
        try (PrintWriter out = response.getWriter()) {
            out.println("<!DOCTYPE html>");
            out.println("<html>");
            out.println("<head>");
            out.println("<meta name='viewport' content='width=device-width, initial-scale=1'>");
            out.println("<title>" + escapedTitle + "</title>");
            out.println("<script src=\"ScriptGUIServlet.js?v=20261212f\"></script><script defer src=\"ScriptParameterEditor.js?v=20261211b\"></script><link rel=\"stylesheet\" href=\"ScriptGUIServlet.css?v=20261212f\">");
            out.println("</head>");
            out.println("<body>");
            out.println("<h1>" + escapedTitle + "</h1>");
            if (sd.getDescription() != null && !sd.getDescription().isEmpty()) {
                out.println("<p>" + sd.getDescription() + "</p>");
            }
            out.println("<table><tr>");
            out.println("<td valign='top'>");
            out.println("<form action='ScriptGUIServlet'>");
            out.println("<div class='parameter-scroll' role='region' aria-label='Script parameters' tabindex='0'>");
            for (Param p : sd.getParams()) {
                ScriptParameterEditor.write(out, p, isBoolean(p));
            }
            if ( sd.getParams().isEmpty() ) {
                out.println("script has no parameters.");
                out.println("<br><br>");
            }
            
            out.println("</div>");
            out.println("<input type='hidden' name='script' value='"+scriptURI+"'>\n");
            out.println("<input type='submit' value='Run script'> <button name='recalculate' value='1'>Recalculate</button>\n");
            out.println("<hr>\n");
            out.println("<input type='submit' value='Print SVG' name='printsvg' value='svg'>\n");
            out.println("<input type='submit' value='Print PDF' name='printpdf' value='pdf'>\n");
            out.println("</form>\n");
            out.println( "</td>\n");
            out.println( "<td valign='top'>\n");
            out.println( "<div border=1></div>\n");
            out.println("<div id='jobStatus'>Waiting for script…</div><progress id='jobProgress'></progress><div id='plotFrame'><div id='plotPlaceholder' role='status'><div class='skeleton-title'></div><div class='skeleton-plot'></div><div class='skeleton-axis'></div><strong id='placeholderMessage'>Autoplot is running on the server</strong><small id='placeholderDetail'>Your plot will appear here when it is ready.</small></div><img hidden id='outputImage' data-src='ScriptGUIServlet?img=1&key="+key+sparams+"' alt='image' width='800' height='500'><canvas hidden id='scriptOverlay'></canvas><div id='scriptReadout' hidden></div></div>\n" );
            out.println( "</td>\n");
            out.println( "</tr>\n");
            out.println( "</table>\n");
            out.println("<br>\n");
            out.println("Console Output:<br><pre id='liveConsole'></pre>\n");
            out.println("<iframe hidden sandbox id='stdoutp' data-src='ScriptGUIServlet?text=1&key="+key+sparams+"' width='800'></iframe>\n" );
            out.println( "<hr>\n" );
            String address = scriptURI.replace("&", "&amp;").replace("<", "&lt;")
                    .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
            out.println("<form id='scriptAddressForm' class='script-address' action='ScriptGUIServlet' method='get'>");
            out.println("<label for='scriptAddress'>Script address</label>");
            out.println("<div class='script-address-row'><input id='scriptAddress' name='script' type='text' required autocomplete='off' spellcheck='false' value='" + address + "'>");
            out.println("<select id='scriptHistory' aria-label='Recent scripts' title='Recent scripts'><option value=''>Recent scripts</option></select><button type='submit'>Go</button></div></form>");
            out.println("Pick <a href='ScriptGUIServletPick'>another</a>...\n");
            out.println("<br><small>key="+key+" "+uri+"</small> ");
            out.println("<script>startScriptAddress();startScriptPage();</script>");
            out.println("</body>");
            out.close();
        }
        
    }

    // <editor-fold defaultstate="collapsed" desc="HttpServlet methods. Click on the + sign on the left to edit the code.">
    /**
     * Handles the HTTP <code>GET</code> method.
     *
     * @param request servlet request
     * @param response servlet response
     * @throws ServletException if a servlet-specific error occurs
     * @throws IOException if an I/O error occurs
     */
    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        processRequest(request, response);
    }

    /**
     * Handles the HTTP <code>POST</code> method.
     *
     * @param request servlet request
     * @param response servlet response
     * @throws ServletException if a servlet-specific error occurs
     * @throws IOException if an I/O error occurs
     */
    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        processRequest(request, response);
    }

    /**
     * Returns a short description of the servlet.
     *
     * @return a String containing servlet description
     */
    @Override
    public String getServletInfo() {
        return "Short description";
    }// </editor-fold>

}
