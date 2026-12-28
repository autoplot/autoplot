
package org.autoplot.jythonsupport.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.HeadlessException;
import java.awt.Toolkit;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.LineNumberReader;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.ConnectException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.swing.AbstractAction;
import javax.swing.Action;
import javax.swing.Icon;
import javax.swing.JDialog;
import javax.swing.JEditorPane;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;
import javax.swing.text.Document;
import javax.swing.text.EditorKit;
import javax.swing.undo.UndoManager;
import jsyntaxpane.DefaultSyntaxKit;
import static jsyntaxpane.DefaultSyntaxKit.CONFIG_SELECTION;
import jsyntaxpane.SyntaxDocument;
import jsyntaxpane.SyntaxStyle;
import jsyntaxpane.SyntaxStyles;
import jsyntaxpane.actions.ActionUtils;
import jsyntaxpane.actions.IndentAction;
import org.autoplot.datasource.AutoplotSettings;
import org.das2.DasApplication;
import org.das2.components.propertyeditor.PropertyEditor;
import org.das2.jythoncompletion.StaticCompletionSource;
import org.das2.jythoncompletion.CompletionContext;
import org.das2.jythoncompletion.CompletionSettings;
import org.das2.jythoncompletion.CompletionSupport;
import org.das2.jythoncompletion.JythonCompletionProvider;
import org.das2.jythoncompletion.Utilities;
import org.das2.util.LoggerManager;
import org.python.core.PyObject;
import org.python.parser.SimpleNode;
import org.das2.qds.ArrayDataSet;
import org.das2.qds.MutablePropertyDataSet;
import org.das2.qds.QDataSet;
import org.autoplot.datasource.DataSourceEditorPanel;
import org.autoplot.datasource.DataSourceEditorPanelUtil;
import org.autoplot.datasource.DataSourceFormatEditorPanel;
import org.autoplot.datasource.DataSourceRegistry;
import org.autoplot.datasource.URISplit;
import org.autoplot.datasource.WindowManager;
import org.autoplot.jythonsupport.JythonToJavaConverter;
import org.autoplot.jythonsupport.JythonUtil;
import org.autoplot.jythonsupport.PyQDataSet;
import org.autoplot.jythonsupport.SimplifyScriptSupport;
import org.autoplot.jythonsupport.StaticCodeAnalysis;
import org.autoplot.jythonsupport.StaticCodeAnalysis.ScriptContext;
import org.das2.qstream.StreamException;
import org.das2.util.FileUtil;
import org.python.core.PySyntaxError;
import org.python.parser.ast.Attribute;
import org.python.parser.ast.Call;
import org.python.parser.ast.Name;
import org.python.parser.ast.Tuple;
import org.python.parser.ast.aliasType;
import org.python.parser.ast.exprType;

/**
 * Special editor for Jython scripts, adding undo and redo actions, bigger/smaller
 * keystrokes and the action "plot."  A property "font" is managed as well, which
 * was introduced when the jython mode in the jsyntaxpane editor was using a poor choice.
 * @author jbf
 */
public class EditorTextPane extends JEditorPane {

    private static final Logger logger= LoggerManager.getLogger("jython.editor");

    protected static final String PROP_FONT= "font";

    private EditorAnnotationsSupport support= new EditorAnnotationsSupport( this );

    private boolean initialized= false;

    /**
     * set the clientProperty to get the context (data source or application).
     */
    public static final String CLIENT_PROPERTY_CONTEXT_QUERY = "ContextQuery";

    public interface ContextQuery {
        public StaticCodeAnalysis.ScriptContext getContext();
    }
    
    private DebugLineNumbersRuler ruler=null;

    /**
     * return the LineNumberRuler which allows PC and breakpoints to be identified.
     * @return 
     */
    public DebugLineNumbersRuler getRuler() {
        return ruler;
    }
    
    public void setRuler( DebugLineNumbersRuler ruler ) {
        this.ruler= ruler;
    }
    
    public EditorTextPane() {

        Runnable run= getInitializeRunnable();
        
        if ( !DasApplication.getDefaultApplication().isHeadless() ) {
            SwingUtilities.invokeLater(run);
        }
        
    }

    public final Runnable getInitializeRunnable() {
        return  new Runnable() {
            @Override
            public void run() {

                final UndoManager undo = new UndoManager();
                
                getActionMap().put( "undo", new AbstractAction( undo.getUndoPresentationName() ) {
                    @Override
                    public void actionPerformed( ActionEvent e ) {
                        if ( undo.canUndo() ) undo.undo();
                    }
                });

                getActionMap().put( "redo", new AbstractAction( undo.getRedoPresentationName() ) {
                    @Override
                    public void actionPerformed( ActionEvent e ) {
                        try {
                            if ( undo.canRedo() ) undo.redo();
                        } catch ( javax.swing.undo.CannotRedoException ex ) {
                            
                        }
                    }
                });

                getActionMap().put( "biggerFont", new AbstractAction( "Text Size Bigger" ) {
                    @Override
                    public void actionPerformed( ActionEvent e ) {
                        Font f= getFont();
                        float size= f.getSize2D();
                        float step= size < 14 ? 1 : 2;
                        setFont( f.deriveFont( Math.min( 40, size + step ) ) );
                    }
                } );

                getActionMap().put( "smallerFont", new AbstractAction( "Text Size Smaller" ) {
                    @Override
                    public void actionPerformed( ActionEvent e ) {
                        Font f= getFont();
                        float size= f.getSize2D();
                        float step= size < 14 ? 1 : 2;
                        setFont( f.deriveFont( Math.max( 4, size - step ) ) );
                    }
                } );

                getActionMap().put( "settings", new AbstractAction( "settings" ) {
                    @Override
                    public void actionPerformed( ActionEvent e ) {
                        CompletionSettings settings= JythonCompletionProvider.getInstance().settings();
                        PropertyEditor p= new PropertyEditor(settings);
                        p.showModalDialog(EditorTextPane.this);
                    }
                } );
                
                getActionMap().put( "plotItem", new AbstractAction( "plotItem" ) {
                    @Override
                    public void actionPerformed( ActionEvent e ) {
                        LoggerManager.logGuiEvent(e);
                        plotItem();
                    }
                } );
                
                getActionMap().put( "developer1", new AbstractAction( "developer1" ) {
                    @Override
                    public void actionPerformed( ActionEvent e ) {
                        LoggerManager.logGuiEvent(e);                
                        showParametersView();
                    }
                } );                
                
                getActionMap().put( "showUsages", new AbstractAction( "showUsages" ) {
                    @Override
                    public void actionPerformed( ActionEvent e ) {
                        LoggerManager.logGuiEvent(e);  
                        showUsages();
                    }
                } );

                getActionMap().put( "importCode", new AbstractAction( "importCode" ) {
                    @Override
                    public void actionPerformed( ActionEvent e ) {
                        LoggerManager.logGuiEvent(e);  
                        doImports();
                    }
                } );
                
                WordSelection.install(EditorTextPane.this);
                
                Toolkit tk= Toolkit.getDefaultToolkit();

                getInputMap().put( KeyStroke.getKeyStroke( KeyEvent.VK_Z,tk.getMenuShortcutKeyMask() ), "undo" );
                getInputMap().put( KeyStroke.getKeyStroke( KeyEvent.VK_Y,tk.getMenuShortcutKeyMask() ), "redo" );
                getInputMap().put( KeyStroke.getKeyStroke( KeyEvent.VK_EQUALS, tk.getMenuShortcutKeyMask() ), "biggerFont" );
                getInputMap().put( KeyStroke.getKeyStroke( KeyEvent.VK_MINUS, tk.getMenuShortcutKeyMask() ), "smallerFont" );
                getInputMap().put( KeyStroke.getKeyStroke( KeyEvent.VK_F5, InputEvent.SHIFT_DOWN_MASK ), "settings" );
                getInputMap().put( KeyStroke.getKeyStroke( KeyEvent.VK_C, InputEvent.SHIFT_DOWN_MASK | InputEvent.CTRL_DOWN_MASK ), "plotItem" );
                getInputMap().put( KeyStroke.getKeyStroke( KeyEvent.VK_U, InputEvent.SHIFT_DOWN_MASK | InputEvent.CTRL_DOWN_MASK ), "showUsages" );
                getInputMap().put( KeyStroke.getKeyStroke( KeyEvent.VK_I, InputEvent.SHIFT_DOWN_MASK | InputEvent.ALT_DOWN_MASK ), "importCode" );
                getInputMap().put( KeyStroke.getKeyStroke( KeyEvent.VK_F12, InputEvent.SHIFT_DOWN_MASK | InputEvent.CTRL_DOWN_MASK ), "developer1" );
                
                doLayout(); // kludge for DefaultSyntaxKit
                DefaultSyntaxKit.initKit();
                
                JPopupMenu oldPopup= EditorTextPane.this.getComponentPopupMenu();
                EditorTextPane.this.setContentType("text/python");

                Properties p= new Properties();
                String f= AutoplotSettings.settings().resolveProperty(AutoplotSettings.PROP_AUTOPLOTDATA );
                File config= new File( new File(f), "config" );
                EditorKit k= EditorTextPane.this.getEditorKit();
                if ( config.exists() && k instanceof jsyntaxpane.syntaxkits.PythonSyntaxKit ) {
                    try {
                        File syntaxPropertiesFile= new File( config, "jsyntaxpane.properties" );
                        logger.log(Level.FINE, "Resetting editor colors using {0}", syntaxPropertiesFile );
                        try ( FileInputStream ins= new FileInputStream( syntaxPropertiesFile ) ) {
                            p.load( ins );
                        }
                    } catch (FileNotFoundException ex) {
                        logger.log(Level.SEVERE, null, ex);
                    } catch (IOException ex) {
                        logger.log(Level.SEVERE, null, ex);
                    }
                    ((jsyntaxpane.syntaxkits.PythonSyntaxKit)k).setConfig( p );
                    String s;
                    s= p.getProperty("Background", "0xFFFFFF");
                    EditorTextPane.this.setBackground( Color.decode( s ) );
                    s= p.getProperty("CaretColor", "0x000000" );
                    EditorTextPane.this.setCaretColor( Color.decode( s ) );
                    s= p.getProperty( CONFIG_SELECTION,"0x99ccff");
                    EditorTextPane.this.setSelectionColor( Color.decode( s ) );
                    SyntaxStyle deft= SyntaxStyles.getInstance().getStyle(null);
                    if ( EditorTextPane.this.getBackground().getRed()<128 ) {
                        deft.setColorString("0xFFFFFF");
                    } else {
                        deft.setColorString("0x000000");
                    }
                    
                }

                String v= System.getProperty("java.version");
                if ( v.startsWith("1.8") || v.startsWith("1.7") ) {
                    
                } else {
                    ((SyntaxDocument)EditorTextPane.this.getDocument()).setUndoManager( new UndoManager() );
                    //TODO: jsyntaxpane has been fixed...
                }
                
                if ( JythonCompletionProvider.getInstance().settings().isTabIsCompletion()==false ) {
                    // See EditorContextMenu line 62
                    Action get = ActionUtils.getAction( EditorTextPane.this, IndentAction.class );
                    if ( get==null ) {
                        logger.warning("Expected to find IndentAction");
                    } else {
                        ((IndentAction)get).setInsertTab(true);
                    }
                }
                
                getDocument().addUndoableEditListener(undo);
                if ( oldPopup!=null ) EditorTextPane.this.setComponentPopupMenu(oldPopup);

                String sf= JythonCompletionProvider.getInstance().settings().getEditorFont();
                setFont( Font.decode(sf) );
                
                ruler = new DebugLineNumbersRuler(EditorTextPane.this);
                ruler.setBreakpointModel( new BreakpointModel(getDocument()) );

                ruler.config(
                    ((DefaultSyntaxKit) EditorTextPane.this.getEditorKit()).getConfig()
                );

                ruler.install(EditorTextPane.this);
                
                initialized= true;
            }

        };
    }
    
    /**
     * used to show the current simplified code used for completions.
     */
    JEditorPane completionsEditorPane= null;

    private void showInCompletionsEditorPane( String scriptPrime, String label) {
        JEditorPane a;
        JDialog d;
        if ( completionsEditorPane==null ) {
            a= new JEditorPane();
            completionsEditorPane= a;
            DefaultSyntaxKit.initKit();
            Properties p= new Properties();
            String f= AutoplotSettings.settings().resolveProperty(AutoplotSettings.PROP_AUTOPLOTDATA );
            File config= new File( new File(f), "config" );
            if ( config.exists() ) { // Note the syntax kit has already been configured.
                try {
                    File syntaxPropertiesFile= new File( config, "jsyntaxpane.properties" );
                    logger.log(Level.FINE, "Resetting editor colors using {0}", syntaxPropertiesFile );
                    try ( FileInputStream in = new FileInputStream( syntaxPropertiesFile ) ) {
                        p.load( in );
                    }
                } catch (FileNotFoundException ex) {
                    logger.log(Level.SEVERE, null, ex);
                } catch (IOException ex) {
                    logger.log(Level.SEVERE, null, ex);
                }
                String s;
                s= p.getProperty("Background", "0xFFFFFF");
                a.setBackground( Color.decode( s ) );
                s= p.getProperty("CaretColor", "0x000000" );
                a.setCaretColor( Color.decode( s ) );
                s= p.getProperty( CONFIG_SELECTION,"0x99ccff");
                EditorTextPane.this.setSelectionColor( Color.decode( s ) );
                SyntaxStyle deft= SyntaxStyles.getInstance().getStyle(null);
                if ( a.getBackground().getRed()<128 ) {
                    deft.setColorString("0xFFFFFF");
                } else {
                    deft.setColorString("0x000000");
                }
                completionsEditorPane.setFont( completionsEditorPane.getFont().deriveFont(10.f) );
            }
            a.setContentType("text/python");
            d= new JDialog();
            d.setTitle(label + " Peek Editor");
            a.setMinimumSize( new Dimension(600,800) );
            a.setPreferredSize( new Dimension(600,800) );
            d.getContentPane().add(new JScrollPane(a));
            d.pack();
        } else {
            a= completionsEditorPane;
            d= (JDialog)SwingUtilities.getWindowAncestor( completionsEditorPane );
            d.setTitle(label + " Peek Editor");
        }
        a.setText(scriptPrime);
        a.setEditable(!"Static Completions".equals(label));
        a.setCaretPosition(0);
        a.setFont( this.getFont() );
        
        d.setVisible(true);

    }
    
    public void showCompletionsView() {
        String selected = this.getSelectedText();
        boolean hasSelection = selected != null && !selected.isEmpty();
        String source = hasSelection ? selected : this.getText();
        int caret = hasSelection ? source.length() : this.getCaretPosition();
        String prefix = source.substring(0, caret);
        try {
            boolean staticEnabled = StaticCompletionSource.isEnabled();
            String scriptPrime = staticEnabled
                ? SimplifyScriptSupport.describeScriptToCompletions(source, caret)
                : SimplifyScriptSupport.simplifyScriptToCompletionsLegacy(prefix);
            showInCompletionsEditorPane(scriptPrime, staticEnabled ? "Static Completions" : "Completions");
        } catch ( NumberFormatException | PySyntaxError ex ) {
            logger.log( Level.WARNING, ex.getMessage(), ex );
            JOptionPane.showMessageDialog( this, ex.toString() );
        }
    }    

    /**
     * show the script used to create the GUI panel.
     */
    public void showParametersView() {
        String script= this.getText();
        String scriptPrime= JythonUtil.simplifyScriptToGetParams2026( script, true );
        showInCompletionsEditorPane( scriptPrime, "Parameters");
    }
    
    /**
     * Ed and I verified that this is being set off of the event thread.
     * @param doc 
     */
    @Override
    public void setDocument(Document doc) {
        if ( !SwingUtilities.isEventDispatchThread() ) {
            logger.fine("called from off the event queue.");
        }
        super.setDocument(doc); //To change body of generated methods, choose Tools | Templates.
    }
        
    /**
     * highlite the places where a variable name is used.
     */
    protected void showUsages() {
        String script= getText();
        String var= getSelectedText();
        if ( var==null || var.length()==0 ) {
            var= EditorAnnotationsSupport.getSymbolAt(this, this.getCaretPosition() );
        }
        support.clearAnnotations();
        setSelectionEnd( getSelectionStart() ); // clear the selection.
        List<SimpleNode> usages= StaticCodeAnalysis.showUsage( script,var );
        for ( SimpleNode use: usages ) {
            support.annotateChars( use.beginLine, use.beginColumn, use.beginColumn+var.length(), EditorAnnotationsSupport.ANNO_USAGE, var, null );
        }
        showWriteWithoutRead();
        showReadButNotAssigned();
    }
    
    /**
     * Annotate the source code associated with an AST node.
     *
     * The old Jython AST provides starting positions but does not consistently provide ending positions. Estimate the length from
     * the node's contents when possible.
     */
    private void annotateDiagnostic(
            SimpleNode n, String annotationType, String message) {
        
        if (n == null || n.beginLine < 1 || n.beginColumn < 1) {
            return;
        }

        int len = 1;

        if (n instanceof Name) {
            len = ((Name) n).id.length();

        } else if (n instanceof org.python.parser.ast.Str) {
            String[] lines = getText().split("\\r?\\n", -1);
            if (n.beginLine <= lines.length) {
                String line = lines[n.beginLine - 1];
                int start = n.beginColumn - 1;
                int q = start;
                while (q < line.length() && "rRuU".indexOf(line.charAt(q)) >= 0) q++;
                if (q < line.length() && (line.charAt(q) == '\'' || line.charAt(q) == '"')) {
                    char quote = line.charAt(q);
                    for (int j = q + 1; j < line.length(); j++) {
                        if (line.charAt(j) == '\\') {
                            j++;
                        } else if (line.charAt(j) == quote) {
                            len = j - start + 1;
                            break;
                        }
                    }
                }
            }

        } else if (n instanceof aliasType) {
            aliasType a = (aliasType) n;

            if (a.asname != null) {
                len = a.asname.length();
            } else {
                len = a.name.length();
            }

        } else if (n instanceof Call) {
            Call c = (Call) n;

            // Highlight the function name rather than its arguments.
            if (c.func instanceof Name) {
                n = c.func;
                len = ((Name) n).id.length();

            } else if (c.func instanceof Attribute) {
                n = c.func;
                len = ((Attribute) n).attr.length();
            }

        } else if (n instanceof Attribute) {
            len = ((Attribute) n).attr.length();
        } else if (n instanceof Tuple) {
            Tuple t = (Tuple) n;

            for (exprType e : t.elts) {
                if (e instanceof Name && e.beginLine == n.beginLine) {
                    int end = e.beginColumn + ((Name) e).id.length();
                    len = Math.max(len, end - n.beginColumn);
                }
            }
        }

        support.annotateChars(
                n.beginLine,
                n.beginColumn,
                n.beginColumn + Math.max(1, len),
                annotationType,
                message,
                null);
    }
    
    private void showDiagnostics(
        List<SimpleNode> nodes, String annotationType, String message) {

        for (SimpleNode n : nodes) {
            annotateDiagnostic(n, annotationType, message);
        }
    }
    
    /**
     * do static analysis on code and highlite results.
     * @throws IllegalArgumentException when the code cannot be parsed.
     */
    void doStaticCodeAnalysis() throws IllegalStateException {
        support.clearAnnotations();

        String script = getText();
        doStaticCodeAnalysis(script);
    }

    /**
     * do static analysis on code and highlite the results.  Script is
     * passed in so that it can be a subset of the editor code in the future.
     * @throws IllegalArgumentException when the code cannot be parsed.
     */
    void doStaticCodeAnalysis( String script ) throws IllegalStateException {

        // Analyze the script once, collecting all categories of diagnostics.

        ContextQuery q= (ContextQuery) getClientProperty(CLIENT_PROPERTY_CONTEXT_QUERY);
        
        ScriptContext sc= q==null ? StaticCodeAnalysis.ScriptContext.APPLICATION : q.getContext();
        
        String pwd= "";
          
        long t0= System.currentTimeMillis();
        
        StaticCodeAnalysis.AnalysisResult result
                = StaticCodeAnalysis.analyze(script, sc, pwd);
        logger.log(Level.FINE, "StaticCodeAnalysis performed: {0}ms", System.currentTimeMillis()-t0);

        // Unused assignments and imports are hints rather than errors.
        for (SimpleNode n : result.unused) {
            if (n instanceof Name && "_".equals(((Name) n).id)) {
                continue;
            }

            String message = "assigned but not read";

            if (n instanceof aliasType) {
                message = "import not used";
            }

            annotateDiagnostic(n,
                    EditorAnnotationsSupport.ANNO_CODE_HINT, message);
        }

        // Undefined symbols.
        showDiagnostics(result.undefined,
                EditorAnnotationsSupport.ANNO_WARNING,
                "name not assigned");

        // Invalid operations on objects of known types.
        showDiagnostics(result.nonCallable,
                EditorAnnotationsSupport.ANNO_WARNING,
                "object is not callable");

        showDiagnostics(result.invalidOperations,
                EditorAnnotationsSupport.ANNO_WARNING,
                "invalid operation for this type of object");

        // Suspicious but syntactically valid Python constructs.
        showDiagnostics(result.discardedComparisons,
                EditorAnnotationsSupport.ANNO_WARNING,
                "comparison result is discarded; did you mean assignment?");

        showDiagnostics(result.duplicateKeys,
                EditorAnnotationsSupport.ANNO_WARNING,
                "duplicate dictionary key");

        showDiagnostics(result.unreachable,
                EditorAnnotationsSupport.ANNO_CODE_HINT,
                "unreachable code");

        // Function signatures and assignment structure.
        showDiagnostics(result.argumentErrors,
                EditorAnnotationsSupport.ANNO_WARNING,
                "incorrect function arguments");

        showDiagnostics(result.unpackingErrors,
                EditorAnnotationsSupport.ANNO_WARNING,
                "incorrect number of values to unpack");

        // Java reflection diagnostics already carry explanatory messages.
        for (StaticCodeAnalysis.JavaDiagnostic d : result.javaDiagnostics) {
            annotateDiagnostic(d.node,
                    EditorAnnotationsSupport.ANNO_WARNING, d.message);
        }
        
    }
    
    protected void showWriteWithoutRead() {
        String script= getText();
        //support.clearAnnotations();
        setSelectionEnd( getSelectionStart() ); // clear the selection.
        List<SimpleNode> writeWithoutRead= StaticCodeAnalysis.showWriteWithoutRead(script);
        for ( SimpleNode n: writeWithoutRead ) {
            int len=1;
            if ( n instanceof Name ) {
                len= ((Name)n).id.length();
                if ( len==1 && ((Name)n).id.equals("_") ) continue;
                support.annotateChars( n.beginLine, n.beginColumn, n.beginColumn+len, EditorAnnotationsSupport.ANNO_CODE_HINT, "assigned but not read", null );
            } else if ( n instanceof aliasType ) {
                aliasType a= ((aliasType)n);
                if ( a.asname!=null ) {
                    len= a.asname.length();
                } else {
                    len= a.name.length();
                }
                support.annotateChars( n.beginLine, n.beginColumn, n.beginColumn+len, EditorAnnotationsSupport.ANNO_CODE_HINT, "import not used", null );
            } else {
                support.annotateChars( n.beginLine, n.beginColumn, n.beginColumn+len, EditorAnnotationsSupport.ANNO_CODE_HINT, "assigned but not read", null );
            }
        }
    }
    
    protected void showReadButNotAssigned() {
        String script= getText();
        //support.clearAnnotations();
        setSelectionEnd( getSelectionStart() ); // clear the selection.
        List<SimpleNode> writeWithoutRead= StaticCodeAnalysis.showReadButNotAssigned(script,true,"");
        for ( SimpleNode n: writeWithoutRead ) {
            int len=1;
            if ( n instanceof Name ) {
                len= ((Name)n).id.length();
            }
            support.annotateChars( n.beginLine, n.beginColumn, n.beginColumn+len, EditorAnnotationsSupport.ANNO_WARNING, "name not assigned", null );
        }
    }
    
    /**
     * offer possible imports and insert an import for the Java class
     */
    protected void doImports() {
        String var= getSelectedText();
        if ( var==null || var.length()==0 ) {
            var= EditorAnnotationsSupport.getSymbolAt(this, this.getCaretPosition() );
        }
        String pkg= JythonToJavaConverter.guessPackage(var);
        
        if ( pkg!=null) {
            String src= getText();
            String src2= JythonToJavaConverter.addImport( src, pkg, var );
            if ( src.equals(src2) ) {
                JOptionPane.showMessageDialog( this,
                "\""+var+"\" is already imported." );
            }

            if ( JOptionPane.OK_OPTION==
                    JOptionPane.showConfirmDialog( this, 
                            "Add import for "+var + " in " +pkg + "?", "Import", 
                            JOptionPane.OK_CANCEL_OPTION ) ) {
                src= JythonToJavaConverter.addImport( src, pkg, var );
                setText(src);
            }
        } else {
            JOptionPane.showMessageDialog( this,
                "No suggestions found." );
        }
        
    }
    
    
    
    /**
     * plot the selected expression, assuming that it is defined where the interpreter is stopped.
     */
    protected void plotItem() {
        String doThis= getSelectedText();
        if ( doThis==null || doThis.length()==0 ) {
           doThis= EditorAnnotationsSupport.getSymbolAt( EditorTextPane.this, EditorTextPane.this.getCaretPosition() );
        }
        logger.log(Level.FINE, "plotItem: {0}", doThis);
        try {
            plotSoon(doThis);
        } catch ( IllegalArgumentException ex ) {
            JOptionPane.showMessageDialog(EditorTextPane.this,
                "<html>A debugging session must be active.  Insert stop to halt script execution.</html>");
        }
    }
    
    @Override
    public String getToolTipText( MouseEvent event ) {
         return support.getToolTipText(event);
    }

    public void setEditorAnnotationsSupport( EditorAnnotationsSupport support ) {
        this.support= support;
    }
    
    public EditorAnnotationsSupport getEditorAnnotationsSupport() {
        return support;
    }
    
    /**
     * kludge in a branch for where "inspect URI" is entered for a formatDataSet
     * command.
     * @param lineStart
     * @param line
     * @param suri 
     */
    private void doInspectURIFormat( int lineStart, String line, String suri ) {
                    
        int uri0= line.indexOf(suri);
        int uri1= uri0 + suri.length();
            
        JPanel parent= new JPanel();
        parent.setLayout( new BorderLayout() );
        URISplit split= URISplit.parse(suri);
        suri= URISplit.format(split);
        
        int i= suri.indexOf('?');
        String ss;
        if ( i>-1 ){
            ss= suri.substring(0,i);
        } else {
            ss= suri;
        }
        Object oeditorPanel= DataSourceRegistry.getInstance().getDataSourceFormatEditorByExt(ss);
        if ( oeditorPanel==null ) {
            logger.log(Level.WARNING, "unable to find editor for: {0}", ss);
        }
        DataSourceFormatEditorPanel editorPanel= (DataSourceFormatEditorPanel)DataSourceRegistry.getInstanceFromClassName( (String)oeditorPanel );
        editorPanel.setURI(suri);
        parent.add(editorPanel.getPanel());
        Icon icon= new javax.swing.ImageIcon(getClass().getResource("/org/autoplot/datasource/fileMag.png") );
        if ( JOptionPane.OK_OPTION==WindowManager.showConfirmDialog( this, parent, "Editing URI", JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE, icon ) ) {
            String newUri= editorPanel.getURI();
            this.setSelectionStart(lineStart+uri0);
            this.setSelectionEnd(lineStart+uri1);
            this.replaceSelection(newUri);
        }    
    }

    protected void inspectURI( ) {
        try {
            int pos= this.getCaretPosition();
            int i0= Utilities.getRowStart( this, pos );
            int i2= Utilities.getRowEnd( this, pos );
        
            int lineStart= i0;
            
            String line= this.getText( i0, i2-i0 );
            int i1= i0;
                
            pos= pos - i0;
            i2= pos;
            i1= i1- i0;
            i0= 0;
            
            if ( line.trim().startsWith("formatDataSet") ) {
                if ( pos<line.length() && line.charAt(pos)=='\'' ) {
                    pos= pos-1;
                }
                int i3= line.lastIndexOf("'",pos);
                if ( i3==-1 ) i3= line.lastIndexOf("\"",pos);
                if ( i3>-1 ) i3= i3+1;
                int i4= line.indexOf("'",i3);
                i4= line.indexOf("\"",i4);
                if ( i4==-1 ) i4= line.length();
                try {
                    String s= line.substring(i3,i4);
                    doInspectURIFormat(lineStart,line,s);
                    return;
                } catch ( IndexOutOfBoundsException ex ) {
                    throw new IndexOutOfBoundsException( ex.getMessage() + ": " + line ); 
                }
            }
        
            CompletionContext cc= CompletionSupport.getCompletionContext( line, pos, i0, i1, i2 );
            if ( cc==null ) {
                JOptionPane.showMessageDialog( this, "<html>String URI argument must start with vap+cdaweb:, vap+inline:, etc", "URI needed", JOptionPane.INFORMATION_MESSAGE );
                return;
            }
            String oldUri= cc.completable;
            if ( oldUri.startsWith("'") ) oldUri= oldUri.substring(1);
            if ( oldUri.endsWith("'") ) oldUri= oldUri.substring(0,oldUri.length()-1);
            if ( oldUri.startsWith("\"") ) oldUri= oldUri.substring(1);
            if ( oldUri.endsWith("\"") ) oldUri= oldUri.substring(0,oldUri.length()-1);            
            
            if ( oldUri.length()==0 || !oldUri.contains(":") ) {
                JOptionPane.showMessageDialog( this, "<html>String URI argument must start with vap+cdaweb:, vap+inline:,etc", "URI needed", JOptionPane.INFORMATION_MESSAGE );
                return;
            }
            
            int uri0= line.indexOf(oldUri);
            int uri1= uri0 + oldUri.length();
            
            JPanel parent= new JPanel();
            parent.setLayout( new BorderLayout() );
            DataSourceEditorPanel p= DataSourceEditorPanelUtil.getDataSourceEditorPanel(parent,oldUri);
            
            Icon icon= new javax.swing.ImageIcon(getClass().getResource("/org/autoplot/datasource/fileMag.png") );
            if ( JOptionPane.OK_OPTION==WindowManager.showConfirmDialog( this, parent, "Editing URI", JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE, icon ) ) {
                String newUri= p.getURI();
                this.setSelectionStart(lineStart+uri0);
                this.setSelectionEnd(lineStart+uri1);
                this.replaceSelection(newUri);
            }
            
        } catch (BadLocationException ex) {
            Logger.getLogger(EditorTextPane.class.getName()).log(Level.SEVERE, null, ex);
        }
    }
    
    /**
     * this makes the connection to another Autoplot.  This should not be called off the event thread.
     * @param doThis expression to evaluate
     */
    private void plot( String doThis ) {
        EditorAnnotationsSupport.ExpressionLookup l= EditorAnnotationsSupport.getExpressionLookup();
        if ( l==null ) {
            throw new IllegalArgumentException("No interpreter available to evaluate expression");
        }
        try {
            PyObject po= l.lookup(doThis);
            if ( po instanceof PyQDataSet ) {
                try {
                    PyQDataSet pds = (PyQDataSet) po;
                    File tmpDir= File.createTempFile( "autoplot", ".qds" ).getParentFile();
                    File tmpfile =  new File( tmpDir, "autoplot.qds" );
                    String cmd = "plot( 'file:" + tmpfile.toString() + "' );";
                    MutablePropertyDataSet mpds= ArrayDataSet.copy(pds.getQDataSet());
                    String oldTitle= (String) mpds.property(QDataSet.TITLE);
                    mpds.putProperty(QDataSet.TITLE, oldTitle==null ? doThis : ( doThis+": "+oldTitle ) );
                    try (FileOutputStream fout = new FileOutputStream(tmpfile)) {
                        new org.das2.qstream.SimpleStreamFormatter().format(mpds, fout, true );
                    }
                    Socket s= new Socket("localhost",12345);
                    try (OutputStream out = s.getOutputStream()) {
                        out.write( ( "plot(None)\n").getBytes() );
                        out.write( ( cmd + "\n").getBytes() );
                    }
                } catch (StreamException ex) {
                    logger.log(Level.SEVERE, ex.getMessage(), ex);
                } catch (IOException ex) {
                    if ( ex instanceof ConnectException ) {
                        JOptionPane.showMessageDialog(this,"<html>Unable to connect to socket 12345."
                                + "<br>Start a second Autoplot and"
                                + "<br>enable the Server feature using"
                                + "<br>[Menubar]&rarr;Options&rarr;Enable Feature&rarr;Server</html>");
                        return;
                    }
                    logger.log(Level.SEVERE, ex.getMessage(), ex);
                }

            } else {
                JOptionPane.showMessageDialog(this,"Selected item is not a dataset");
            }

        } catch ( HeadlessException e  ) {
            JOptionPane.showMessageDialog(this,"Selected item caused exception: " + e.toString() );
        }        
    }
    
    /**
     * send the QDataSet resolved from the String doThis to the Autoplot server on port 12345.
     * @param doThis an expression evaluated by the current interpreter.
     * @throws IllegalArgumentException if a session is not running.
     */
    void plotSoon( final String doThis ) {
        EditorAnnotationsSupport.ExpressionLookup l= EditorAnnotationsSupport.getExpressionLookup();
        if ( l==null ) {
            throw new IllegalArgumentException("Session is not running.  There must be an active debugger to plot variables.");
        }
        Runnable run= new Runnable() {
            @Override
            public void run() {
                plot(doThis);
            }
        };
        new Thread(run,"plotExpression").start();
    }
    
    /**
     * copy the file into a string using readLine and a StringBuilder.
     * @param f the file
     * @return the string contents.
     * @throws FileNotFoundException
     * @throws IOException 
     */
    public static String loadFileToString( File f ) throws FileNotFoundException, IOException {
        return FileUtil.readFileToString(f);
    }

    public void loadFile( File f ) throws FileNotFoundException, IOException {
        try {
            final String s= loadFileToString(f);
            //setDirty(false);
            if ( initialized ) {
                Document d = this.getDocument();
                d.remove( 0, d.getLength() );
                d.insertString( 0, s, null );
            } else {
                SwingUtilities.invokeLater( new Runnable() { 
                    @Override
                    public void run() {
                        try {
                            Document d = EditorTextPane.this.getDocument();
                            d.remove( 0, d.getLength() );
                            d.insertString( 0, s, null );
                        } catch (BadLocationException ex) {
                            logger.log(Level.SEVERE, ex.getMessage(), ex);
                        }
                    }
                });
            }
        } catch (BadLocationException ex) {
            throw new RuntimeException(ex);
        }
    }

    String[] jumpToList( ) {
        LineNumberReader reader;
        List<String> jumpToList= new ArrayList();
        jumpToList.add("1:top");
        try {
            Document d = EditorTextPane.this.getDocument();
            String s= d.getText( 0, d.getLength() );
            reader= new LineNumberReader( new StringReader(s) );
            String line="";
            
            int length= -1;
            try {
                while ( line!=null ) {
                    if ( line.trim().startsWith("def ") && line.contains("(") ) {
                        int i= line.indexOf("(");
                        jumpToList.add( reader.getLineNumber() + ":" + line.substring(0,i) );
                    } else if ( line.startsWith("class ") && line.contains(":") ) {
                        int i= line.indexOf("(");
                        if ( i>-1 ) {
                            jumpToList.add( reader.getLineNumber() + ":" + line.substring(0,i) );
                        } else {
                            jumpToList.add( reader.getLineNumber() + ":" + line );
                        }
                    }
                    
                    length= reader.getLineNumber()+1;
                    line= reader.readLine();
                }
            } finally {
                reader.close();
            }
            jumpToList.add( String.format( Locale.US, "%d:bottom",(length) ) );
            return jumpToList.toArray( new String[jumpToList.size()] );
        } catch ( IOException ex ) {
            return jumpToList.toArray( new String[jumpToList.size()] );
        } catch (BadLocationException ex) {
            logger.log(Level.SEVERE, ex.getMessage(), ex);
            return jumpToList.toArray( new String[jumpToList.size()] );
        }
        
    }
    
    @Override
    public void setFont(Font font) {
        super.setFont(font);
    }

}
