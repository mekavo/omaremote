package io.omaremote.android

/** Main-thread ownership for deferred UI effects. */
internal class IntentGeneration {
    private var generation=0L
    fun advance():Long {generation++;return generation}
    fun current():Long=generation
    fun accepts(value:Long)=value==generation
}
