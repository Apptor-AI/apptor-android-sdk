package com.apptorai.push.internal

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle

/**
 * The Context `ApptorOptions.urlHandler` is given: the application context,
 * whose activity starts always carry [Intent.FLAG_ACTIVITY_NEW_TASK]. The tap
 * activity it replaces has an empty task affinity and is excluded from
 * recents, so an activity started from it would land in a hidden task; and
 * an application context cannot start an activity without the flag.
 */
internal class NewTaskContext(base: Context) : ContextWrapper(base) {
    override fun startActivity(intent: Intent) = super.startActivity(withNewTask(intent))

    override fun startActivity(intent: Intent, options: Bundle?) = super.startActivity(withNewTask(intent), options)

    override fun startActivities(intents: Array<out Intent>) = super.startActivities(withNewTask(intents))

    override fun startActivities(intents: Array<out Intent>, options: Bundle?) =
        super.startActivities(withNewTask(intents), options)

    private fun withNewTask(intent: Intent) = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun withNewTask(intents: Array<out Intent>): Array<Intent> =
        Array(intents.size) { i -> if (i == 0) withNewTask(intents[0]) else Intent(intents[i]) }
}
