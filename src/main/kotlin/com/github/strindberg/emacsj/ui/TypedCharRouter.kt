package com.github.strindberg.emacsj.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.actionSystem.ActionPlan
import com.intellij.openapi.editor.actionSystem.TypedAction
import com.intellij.openapi.editor.actionSystem.TypedActionHandler
import com.intellij.openapi.editor.actionSystem.TypedActionHandlerEx
import com.intellij.openapi.util.Disposer

/**
 * Routes characters typed in an editor to the delegate waiting for them, instead of into the document.
 *
 * The routing handler sits on top of the platform's raw typed-action handler, and only while at least one delegate has
 * a route open: the first route installs it, and disposing the last one takes it out again. That way nothing of the
 * plugin is left in the platform's handler chain between sessions.
 *
 * Interception happens at the raw handler, not in `IdeEventQueue`, because macro playback types a recorded string by
 * calling [TypedAction] directly. No key event is involved.
 *
 * If another handler has been stacked on top by the time the last route closes, the routing handler is left where it
 * is, as a pass-through, since removing it would also remove the other one. Whether it is still in the chain later
 * cannot be told from here, since another plugin may drop it by restoring a handler from below it. A route that finds
 * none of the routing handlers on top therefore installs a new one. Stacked routing handlers are harmless: they all
 * read the same routes, so the topmost one takes the character and the ones below only ever pass typing on.
 */
internal object TypedCharRouter {

    private val routes = mutableListOf<Route>()

    /** Every routing handler installed and not yet taken out again, the most recently installed last. */
    private val handlers = mutableListOf<RoutingHandler>()

    /** Sends typed characters to [handle] while [isAccepting] holds, until [parent] is disposed. */
    fun route(parent: Disposable, isAccepting: () -> Boolean, handle: (String) -> Unit) {
        val route = Route(isAccepting, handle)
        routes += route
        install()
        Disposer.register(parent) {
            routes -= route
            if (routes.isEmpty()) {
                uninstall()
            }
        }
    }

    /** The handler below the router: what typing has to go through to reach the document while a route is open. */
    fun bypass(): TypedActionHandler = handlers.lastOrNull()?.next ?: TypedAction.getInstance().rawHandler

    private fun install() {
        val typedAction = TypedAction.getInstance()
        if (handlers.none { it === typedAction.rawHandler }) {
            handlers += RoutingHandler(typedAction.rawHandler).also { typedAction.setupRawHandler(it) }
        }
    }

    private fun uninstall() {
        val typedAction = TypedAction.getInstance()
        while (true) {
            val top = handlers.firstOrNull { it === typedAction.rawHandler } ?: break
            typedAction.setupRawHandler(top.next)
            handlers -= top
        }
    }

    private fun acceptingRoute(): Route? = routes.lastOrNull { it.isAccepting() }

    private class Route(val isAccepting: () -> Boolean, val handle: (String) -> Unit)

    private class RoutingHandler(val next: TypedActionHandler) : TypedActionHandlerEx {

        override fun execute(editor: Editor, charTyped: Char, dataContext: DataContext) {
            acceptingRoute()?.handle(charTyped.toString()) ?: next.execute(editor, charTyped, dataContext)
        }

        /** Lets the platform draft its zero-latency rendering of the character, unless a delegate is taking it. */
        override fun beforeExecute(editor: Editor, c: Char, context: DataContext, plan: ActionPlan) {
            if (acceptingRoute() == null) {
                (next as? TypedActionHandlerEx)?.beforeExecute(editor, c, context, plan)
            }
        }
    }
}
