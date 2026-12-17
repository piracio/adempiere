/******************************************************************************
 * Product: Posterita Ajax UI 												  *
 * Copyright (C) 2007 Posterita Ltd.  All Rights Reserved.                    *
 * This program is free software; you can redistribute it and/or modify it    *
 * under the terms version 2 of the GNU General Public License as published   *
 * by the Free Software Foundation. This program is distributed in the hope   *
 * that it will be useful, but WITHOUT ANY WARRANTY; without even the implied *
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.           *
 * See the GNU General Public License for more details.                       *
 * You should have received a copy of the GNU General Public License along    *
 * with this program; if not, write to the Free Software Foundation, Inc.,    *
 * 59 Temple Place, Suite 330, Boston, MA 02111-1307 USA.                     *
 * For the text or an alternative of this public license, you may reach us    *
 * Posterita Ltd., 3, Draper Avenue, Quatre Bornes, Mauritius                 *
 * or via info@posterita.org or http://www.posterita.org/                     *
 *****************************************************************************/

package org.adempiere.webui.session;

import java.util.List;

import javax.servlet.http.HttpSession;

import org.compiere.util.CLogger;
import org.compiere.util.Env;
import org.zkoss.util.Locales;
import org.zkoss.zk.ui.Component;
import org.zkoss.zk.ui.Desktop;
import org.zkoss.zk.ui.Execution;
import org.zkoss.zk.ui.Executions;
import org.zkoss.zk.ui.Session;
import org.zkoss.zk.ui.event.Event;
import org.zkoss.zk.ui.event.EventThreadCleanup;
import org.zkoss.zk.ui.event.EventThreadInit;
import org.zkoss.zk.ui.event.EventThreadResume;
import org.zkoss.zk.ui.util.ExecutionCleanup;
import org.zkoss.zk.ui.util.ExecutionInit;

/**
 * Binds every thread that serves a session to THAT SESSION's canonical context
 * object (single ServerContext per native HttpSession), instead of copying the
 * session context into a per-thread object.
 *
 * Backport of the upstream session-consistency fix (Heng Sin, Nov-Dec 2021,
 * issue #3684 lineage; same bug family as SF tracker 2832968 / GH #4253 /
 * GH #4513: "duplicated session", cross-user context bleed under load).
 *
 * Why: Env.getCtx() resolves through a static CGLIB proxy (ZkContextProvider)
 * to ServerContext.getCurrentInstance() -- the ThreadLocal of the CALLING
 * thread.  The pre-fix design copied the session context into the thread-local
 * with clear()+putAll() on every execution and wrote it back on cleanup; with
 * InheritableThreadLocal, a thread spawned under load inherits a context object
 * that may be shared with another session's thread, and the in-place mutation
 * then bleeds one user's context into another (reports: "SessionUser=A,
 * ContextUser=B" during busy time; "ContextUser=0" when the event-thread
 * fallback created an empty context).
 *
 * Fix (same approach as upstream master):
 *  - the canonical context is ONE ServerContext per native HttpSession
 *    (attribute SESSION_CTX), created lazily;
 *  - every thread entry point (execution init, event-thread init, resume)
 *    BINDS the thread-local to that canonical object -- no copies, no
 *    in-place mutation of inherited objects, no write-back;
 *  - writes through Env land directly in the session-scoped canonical
 *    context, so all tabs/threads of a session share one consistent context
 *    (this also fixes same-user multiple browsers/instances);
 *  - the AbstractADWindowPanel "Bug 2832968 check" guard remains as a
 *    tripwire with extended diagnostics.
 *
 * @author <a href="mailto:agramdass@gmail.com">Ashley G Ramdass</a>
 * @date Feb 25, 2007
 * @version $Revision: 0.10 $
 */
public class SessionContextListener implements ExecutionInit,
        ExecutionCleanup, EventThreadInit, EventThreadResume, EventThreadCleanup
{
	private final static CLogger log = CLogger.getCLogger(SessionContextListener.class);

	public static final String SERVLET_SESSION_ID = "servlet.sessionId";
    public static final String SESSION_CTX = "WebUISessionContext";

    /**
     * The session's canonical context: one ServerContext per native HttpSession.
     * Created lazily on first access; never copied, never replaced per thread.
     *
     * @param exec current execution (may be null on odd threads)
     * @return canonical context, or null when no desktop/session is reachable
     */
    private static ServerContext canonicalContext(Execution exec)
    {
        if (exec == null)
            return null;
        try
        {
            Desktop desktop = exec.getDesktop();
            if (desktop == null)
                return null;
            Session session = desktop.getSession();
            if (session == null)
                return null;
            HttpSession http = (HttpSession) session.getNativeSession();
            if (http == null)
                return null;
            ServerContext ctx = (ServerContext) http.getAttribute(SESSION_CTX);
            if (ctx == null)
            {
                // double-checked creation: one canonical context per session,
                // even when several threads enter simultaneously
                synchronized (SessionContextListener.class)
                {
                    ctx = (ServerContext) http.getAttribute(SESSION_CTX);
                    if (ctx == null)
                    {
                        ctx = ServerContext.newInstance();
                        ctx.setProperty(SERVLET_SESSION_ID, http.getId());
                        ctx.setProperty("#UI", "WebUI"); // 3.9.1 parity: original listener set this
                        http.setAttribute(SESSION_CTX, ctx);
                        if (log.isLoggable(java.util.logging.Level.FINER))
                            log.finer("Canonical context created for session " + http.getId());
                    }
                }
            }
            return ctx;
        }
        catch (Exception e)
        {
            if (log.isLoggable(java.util.logging.Level.FINE))
                log.fine("canonicalContext: " + e);
            return null;
        }
    }

    /**
     * Bind this thread to the session's canonical context.
     */
    private static void bindCanonical(Execution exec)
    {
        ServerContext canonical = canonicalContext(exec);
        if (canonical != null)
        {
            ServerContext.setCurrentInstance(canonical);
        }
        else
        {
            // no desktop/session reachable (should not happen for web threads):
            // fresh per-thread context, same as the pre-fix fallback
            ServerContext.newInstance();
        }
    }

    /**
     * @param exec
     * @param parent
     *
     * @see ExecutionInit#init(Execution, Execution)
     */
    public void init(Execution exec, Execution parent)
    {
        if (parent == null)
        {
            bindCanonical(exec);
            //set locale
            Locales.setThreadLocal(Env.getLanguage(Env.getCtx()).getLocale());
        }
    }

    /**
     * @param exec
     * @param parent
     * @param errs
     * @see ExecutionCleanup#cleanup(Execution, Execution, List)
     */
    public void cleanup(Execution exec, Execution parent, List errs)
    {
        if (parent == null)
        {
            // No write-back: the thread-local IS the session's canonical
            // context; Env writes landed there directly.  Just unbind.
            ServerContext.dispose();
        }
    }

    /**
     * @param comp
     * @param evt
     * @see EventThreadInit#prepare(Component, Event)
     */
    public void prepare(Component comp, Event evt)
    {
    }

    /**
     * @param comp
     * @param evt
     * @see EventThreadInit#init(Component, Event)
     */
    public boolean init(Component comp, Event evt)
    {
        // Bind to the session's canonical context via the current execution's
        // desktop -- NOT via an execution attribute that may be missing on
        // event threads (pre-fix fallback created an EMPTY context here:
        // "ContextUser=0" reports).
        bindCanonical(Executions.getCurrent());

        //set locale
        Locales.setThreadLocal(Env.getLanguage(Env.getCtx()).getLocale());

		return true;
    }

    /**
     * @param comp
     * @param evt
     * @see EventThreadResume#beforeResume(Component, Event)
     */
    public void beforeResume(Component comp, Event evt)
    {
    }

    /**
     * @param comp
     * @param evt
     * @see EventThreadResume#afterResume(Component, Event)
     */
    public void afterResume(Component comp, Event evt)
    {
        bindCanonical(Executions.getCurrent());

        //set locale
        Locales.setThreadLocal(Env.getLanguage(Env.getCtx()).getLocale());
    }

    /**
     * @param comp
     * @param evt
     * @see EventThreadResume#abortResume(Component, Event)
     */
    public void abortResume(Component comp, Event evt)
    {
    }

    /**
     * @param comp
     * @param evt
     * @param errs
     * @see EventThreadCleanup#cleanup(Component, Event, List)
     */
	public void cleanup(Component comp, Event evt, List errs) throws Exception 
	{
    	ServerContext.dispose();
	}

	/**
	 * @param comp
	 * @param evt
	 * @see EventThreadCleanup#complete(Component, Event) 
	 */
	public void complete(Component comp, Event evt) throws Exception 
	{
	}
}