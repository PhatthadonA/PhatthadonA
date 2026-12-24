package gallerybridge.core

import java.io.File

/** Usage: demoPhone --args="http://localhost:8787 <phone key>". Prints Claude's key, then serves until killed. */
fun main(args: Array<String>) {
    val gallery = FakeGallery().apply {
        for (i in 1L..40) add(i, "DCIM/Camera/", taken = "2025-04-%02dT09:00".format(1 + i % 28))
        add(41, "Pictures/Screenshots/", "Screenshot_1.png")
        add(42, "Download/", "copy.jpg", content = "content-1")
    }
    val plans = PlanStore(File.createTempFile("plans", ".json").also { it.delete() })
    val tools = GalleryTools(gallery, plans, { Privacy(allowThumbnails = true) })
    val pairing = Pairing(args[1])
    println("CLAUDE_KEY=${pairing.claudeKey}")
    BridgeClient(RelayUrl.parse(args[0])!!, pairing, McpServer(tools.all, "demo")) { println("STATE=$it") }.start()
    Thread.currentThread().join()
}
