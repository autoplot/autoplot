package org.autoplot.servlet;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import javax.servlet.*;
import javax.servlet.http.*;
import org.autoplot.ApplicationModel;
import org.autoplot.datasource.DataSetURI;
import org.autoplot.dom.*;
import org.das2.datum.DatumRangeUtil;
import org.das2.util.monitor.NullProgressMonitor;

/** Experimental, authenticated interactive plotting endpoint. */
public class InteractiveServlet extends HttpServlet {
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 0,
            TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(8));
    private static final String KEY = InteractiveServlet.class.getName();

    private static class State implements HttpSessionBindingListener {
        volatile String phase = "Ready";
        volatile boolean busy;
        volatile boolean closed;
        volatile boolean cancelled;
        volatile byte[] image;
        volatile NullProgressMonitor monitor;
        volatile String xrange = "";
        ApplicationModel model;
        public void valueBound(HttpSessionBindingEvent e) { }
        public void valueUnbound(HttpSessionBindingEvent e) {
            closed = true;
            cancelled = true;
            if (monitor != null) monitor.cancel();
            image = null;
        }
    }

    private boolean allowed(HttpServletRequest req, HttpServletResponse res) throws IOException {
        // Explicit opt-in; deploy only behind authentication and network isolation.
        if (false || req.getRemoteUser() == null) {
            res.sendError(403, "Interactive plotting requires explicit enablement and container authentication.");
            return false;
        }
        return true;
    }

    private State state(HttpServletRequest req) {
        HttpSession session = req.getSession();
        synchronized (session) {
            State s = (State) session.getAttribute(KEY);
            if (s == null) { s = new State(); session.setAttribute(KEY, s); }
            return s;
        }
    }

    @Override protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        if (!allowed(req, res)) return;
        State s = state(req);
        res.setHeader("Cache-Control", "no-store");
        if ("image".equals(req.getParameter("action"))) {
            byte[] png = s.image;
            if (png == null) { res.sendError(404); return; }
            res.setContentType("image/png"); res.getOutputStream().write(png); return;
        }
        res.setContentType("text/plain;charset=UTF-8");
        NullProgressMonitor m = s.monitor;
        PrintWriter out = res.getWriter();
        out.println(s.busy); out.println(s.image != null);
        out.println(m == null ? -1 : m.getTaskSize());
        out.println(m == null ? 0 : m.getTaskProgress());
        out.println(s.xrange.replace('\n', ' '));
        out.println(s.phase);
    }

    @Override protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        if (!allowed(req, res)) return;
        // Custom header prevents ordinary cross-site form submissions.
        if (!"1".equals(req.getHeader("X-Autoplot-Interactive"))) { res.sendError(403); return; }
        State s = state(req);
        String action = req.getParameter("action");
        if ("cancel".equals(action)) {
            s.cancelled = true;
            if (s.monitor != null) s.monitor.cancel();
            return;
        }
        final String uri = req.getParameter("uri");
        final String range = req.getParameter("range");
        if (!"plot".equals(action) && !"range".equals(action)) { res.sendError(400); return; }
        if ("plot".equals(action) && (uri == null || uri.length() > 8192 || !ServletUtil.isWhitelisted(uri))) {
            res.sendError(403, "URI must be explicitly whitelisted"); return;
        }
        synchronized (s) {
            if (s.busy) { res.sendError(409); return; }
            if ("range".equals(action) && (s.model == null || range == null || range.length() > 256)) { res.sendError(400); return; }
            s.busy = true; s.cancelled = false; s.phase = "Queued";
            try { workers.execute(() -> run(s, action, uri, range)); }
            catch (RejectedExecutionException ex) { s.busy = false; s.phase = "Server busy"; res.sendError(503); return; }
        }
        res.setStatus(202);
    }

    private void run(State s, String action, String uri, String range) {
        try {
            if (s.closed || s.cancelled) return;
            if ("plot".equals(action)) {
                s.phase = "Initializing Autoplot";
                System.setProperty("java.awt.headless", "true");
                ApplicationModel model = new ApplicationModel();
                model.addDasPeersToAppAndWait();
                Application dom = model.getDocumentModel();
                dom.getController().getCanvas().setWidth(900);
                dom.getController().getCanvas().setHeight(500);
                model.getCanvas().prepareForOutput(900, 500);
                s.phase = "Reading data";
                NullProgressMonitor monitor = new NullProgressMonitor();
                s.monitor = monitor;
                if (s.cancelled) return;
                model.setDataSet(DataSetURI.getDataSource(uri).getDataSet(monitor));
                if (s.cancelled) return;
                s.model = model;
            } else {
                s.phase = "Changing axis range";
                Axis axis = s.model.getDocumentModel().getPlots(0).getXaxis();
                axis.setRange(DatumRangeUtil.parseDatumRange(range, axis.getController().getDasAxis().getUnits()));
            }
            s.monitor = null;
            s.phase = "Waiting for layout and rendering";
            s.model.waitUntilIdle();
            if (s.cancelled || s.closed) return;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            s.model.getCanvas().writeToPng(out, 900, 500);
            if (!s.cancelled && !s.closed) {
                s.xrange = s.model.getDocumentModel().getPlots(0).getXaxis().getRange().toString();
                s.image = out.toByteArray(); s.phase = "Ready";
            }
        } catch (Exception ex) {
            log("Interactive plot failed", ex); s.phase = "Error: " + ex.getClass().getSimpleName();
        } finally {
            if (s.cancelled) s.phase = "Cancelled";
            s.monitor = null; s.busy = false;
        }
    }

    @Override public void destroy() { workers.shutdownNow(); super.destroy(); }
}
