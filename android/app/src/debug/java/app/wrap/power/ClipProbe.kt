@file:JvmName("ClipProbe")
package app.wrap.power

/** Test only: `CLASSPATH=<apk> app_process / app.wrap.power.ClipProbe` runs as the same user as Shizuku. Never prints the text itself. */
fun main() {
    val w = ClipWatch()
    println("listening ok; current text length: ${w.current()?.length ?: "none, or secret"}")
    println("next copy length: ${w.next(20_000)?.length ?: "nothing copied in 20 s, or secret"}")
    System.exit(0)
}
