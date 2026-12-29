package com.exoplayerprofiler.gradle

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.analysis.Analyzer
import org.objectweb.asm.tree.analysis.BasicVerifier

/**
 * Fixture classes are generated with ASM, so the Media3 and IMA types they call need not exist:
 * the weaver matches owner, name and descriptor only.
 */
class WeaverTest {

    private val none = CallerMatcher(emptyList())

    private fun fixture(
        className: String = "app/Fixture",
        methodName: String = "run",
        desc: String = "()V",
        body: org.objectweb.asm.MethodVisitor.() -> Unit,
    ): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, className, null, "java/lang/Object", null)
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, methodName, desc, null, null)
        mv.visitCode()
        mv.body()
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun node(bytes: ByteArray) = ClassNode().also { ClassReader(bytes).accept(it, 0) }

    private fun calls(bytes: ByteArray): List<String> =
        node(bytes).methods.flatMap { m -> m.instructions.toArray().filterIsInstance<MethodInsnNode>().map { "${it.owner}.${it.name}" } }

    private fun opcodes(bytes: ByteArray, method: String = "run"): List<Int> =
        node(bytes).methods.first { it.name == method }.instructions.toArray().map { it.opcode }.filter { it >= 0 }

    private val facade = Hooks.FACADE

    private fun buildPlayer(mv: org.objectweb.asm.MethodVisitor) = with(mv) {
        visitTypeInsn(Opcodes.NEW, Hooks.EXO_BUILDER)
        visitInsn(Opcodes.DUP)
        visitInsn(Opcodes.ACONST_NULL)
        visitMethodInsn(Opcodes.INVOKESPECIAL, Hooks.EXO_BUILDER, "<init>", "(Landroid/content/Context;)V", false)
        visitMethodInsn(Opcodes.INVOKEVIRTUAL, Hooks.EXO_BUILDER, "build", "()Landroidx/media3/exoplayer/ExoPlayer;", false)
        visitInsn(Opcodes.POP)
        visitInsn(Opcodes.RETURN)
    }

    /** The stack must stay consistent: a BasicVerifier pass over every method catches a wrong DUP/POP. */
    private fun assertStackConsistent(bytes: ByteArray) {
        val n = node(bytes)
        for (m in n.methods) Analyzer(BasicVerifier()).analyze(n.name, m)
    }

    @Test
    fun `rule 1 inserts the player hook once after build and the context hook before the constructor`() {
        val out = Weaver.transform(fixture { buildPlayer(this) }, none)
        assertEquals(
            listOf("$facade.onBuilderContext", "androidx/media3/exoplayer/ExoPlayer\$Builder.<init>", "androidx/media3/exoplayer/ExoPlayer\$Builder.build", "$facade.onPlayerBuilt"),
            calls(out).filterNot { it.startsWith("java/") },
        )
        // build(), then DUP, then the hook that consumes the duplicate.
        val ops = opcodes(out)
        val build = ops.lastIndexOf(Opcodes.INVOKEVIRTUAL)
        assertEquals(listOf(Opcodes.DUP, Opcodes.INVOKESTATIC), ops.subList(build + 1, build + 3))
        assertStackConsistent(out)
    }

    @Test
    fun `every builder constructor with a leading Context gets the context hook`() {
        val factory = "Landroidx/media3/exoplayer/RenderersFactory;"
        for (rest in listOf(factory, "$factory$factory", "JI$factory")) {
            val desc = "(Landroid/content/Context;$rest)V"
            val bytes = fixture {
                visitTypeInsn(Opcodes.NEW, Hooks.EXO_BUILDER)
                visitInsn(Opcodes.DUP)
                visitInsn(Opcodes.ACONST_NULL)
                for (type in org.objectweb.asm.Type.getArgumentTypes(desc).drop(1)) {
                    visitInsn(
                        when (type.sort) {
                            org.objectweb.asm.Type.LONG -> Opcodes.LCONST_0
                            org.objectweb.asm.Type.INT -> Opcodes.ICONST_0
                            else -> Opcodes.ACONST_NULL
                        },
                    )
                }
                visitMethodInsn(Opcodes.INVOKESPECIAL, Hooks.EXO_BUILDER, "<init>", desc, false)
                visitInsn(Opcodes.POP)
                visitInsn(Opcodes.RETURN)
            }
            val out = Weaver.transform(bytes, none)
            assertEquals(desc, 1, calls(out).count { it == "$facade.onBuilderContext" })
            assertStackConsistent(out)
        }
    }

    @Test
    fun `a build call from an excluded caller gets no player hook but still gives the context`() {
        for (pattern in listOf("app.Fixture", "app.*", "app.Fixture#run", "app/Fixture")) {
            val out = Weaver.transform(fixture { buildPlayer(this) }, CallerMatcher(listOf(pattern)))
            assertTrue(pattern, "$facade.onPlayerBuilt" !in calls(out))
            assertTrue(pattern, "$facade.onBuilderContext" in calls(out))
        }
    }

    @Test
    fun `an exclusion that does not match changes nothing`() {
        for (pattern in listOf("app.Other", "other.*", "app.Fixture#other")) {
            val out = Weaver.transform(fixture { buildPlayer(this) }, CallerMatcher(listOf(pattern)))
            assertTrue(pattern, "$facade.onPlayerBuilt" in calls(out))
        }
    }

    private fun imaRegistration(owner: String, name: String, listenerType: String) = fixture {
        visitInsn(Opcodes.ACONST_NULL)
        visitTypeInsn(Opcodes.CHECKCAST, owner)
        visitInsn(Opcodes.ACONST_NULL)
        visitMethodInsn(Opcodes.INVOKEINTERFACE, owner, name, "(L$listenerType;)V", true)
        visitInsn(Opcodes.RETURN)
    }

    @Test
    fun `rule 2 wraps the listener before each IMA registration and removal`() {
        // The listener is wrapped in place: no entry is appended to IMA's listener list, so an
        // app that removes itself during IMA's dispatch callback still is the entry it was
        // without the plugin installed.
        val ima = "com/google/ads/interactivemedia/v3/api/"
        val cases = listOf(
            Triple("${ima}AdsManager", "addAdEventListener", Hooks.AD_EVENT_LISTENER),
            Triple("${ima}AdsManager", "removeAdEventListener", Hooks.AD_EVENT_LISTENER),
            Triple("${ima}AdsManager", "addAdErrorListener", Hooks.AD_ERROR_LISTENER),
            Triple("${ima}AdsManager", "removeAdErrorListener", Hooks.AD_ERROR_LISTENER),
            Triple("${ima}StreamManager", "addAdEventListener", Hooks.AD_EVENT_LISTENER),
            Triple("${ima}StreamManager", "removeAdEventListener", Hooks.AD_EVENT_LISTENER),
            Triple("${ima}StreamManager", "addAdErrorListener", Hooks.AD_ERROR_LISTENER),
            Triple("${ima}StreamManager", "removeAdErrorListener", Hooks.AD_ERROR_LISTENER),
            Triple("${ima}AdsLoader", "addAdErrorListener", Hooks.AD_ERROR_LISTENER),
            Triple("${ima}AdsLoader", "removeAdErrorListener", Hooks.AD_ERROR_LISTENER),
        )
        for ((owner, name, type) in cases) {
            val out = Weaver.transform(imaRegistration(owner, name, type), none)
            val wrap = if (type == Hooks.AD_EVENT_LISTENER) "wrapAdEventListener" else "wrapAdErrorListener"
            assertEquals("$owner.$name", 1, calls(out).count { it == "$facade.$wrap" })
            assertEquals("$owner.$name", 0, calls(out).count { it == "$facade.observeAds" })
            val ops = opcodes(out)
            val invoke = ops.indexOf(Opcodes.INVOKEINTERFACE)
            assertEquals(listOf(Opcodes.INVOKESTATIC, Opcodes.CHECKCAST), ops.subList(invoke - 2, invoke))
            assertStackConsistent(out)
        }
    }

    @Test
    fun `rule 2 ignores a non IMA owner and an AdsLoader event listener`() {
        val fl = imaRegistration("com/quickplay/vstb7/player/ima/internal/csai/QPPrefetchAdsManager", "addAdEventListener", Hooks.AD_EVENT_LISTENER)
        assertSame(fl, Weaver.transform(fl, none))
        assertTrue("$facade.wrapAdEventListener" !in calls(Weaver.transform(fl, none)))
        val loaderEvent = imaRegistration("com/google/ads/interactivemedia/v3/api/AdsLoader", "addAdEventListener", Hooks.AD_EVENT_LISTENER)
        assertSame(loaderEvent, Weaver.transform(loaderEvent, none))
    }

    @Test
    fun `rule 3 wraps the listener given to a Media3 IMA builder`() {
        for (owner in Hooks.MEDIA3_IMA_BUILDERS) {
            for ((name, type, wrap) in listOf(
                Triple("setAdEventListener", Hooks.AD_EVENT_LISTENER, "wrapAdEventListener"),
                Triple("setAdErrorListener", Hooks.AD_ERROR_LISTENER, "wrapAdErrorListener"),
            )) {
                val bytes = fixture {
                    visitInsn(Opcodes.ACONST_NULL)
                    visitTypeInsn(Opcodes.CHECKCAST, owner)
                    visitInsn(Opcodes.ACONST_NULL)
                    visitTypeInsn(Opcodes.CHECKCAST, type)
                    visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, name, "(L$type;)L$owner;", false)
                    visitInsn(Opcodes.POP)
                    visitInsn(Opcodes.RETURN)
                }
                val out = Weaver.transform(bytes, none)
                assertEquals("$owner.$name", 1, calls(out).count { it == "$facade.$wrap" })
                val ops = opcodes(out)
                val invoke = ops.lastIndexOf(Opcodes.INVOKEVIRTUAL)
                assertEquals(listOf(Opcodes.INVOKESTATIC, Opcodes.CHECKCAST), ops.subList(invoke - 2, invoke))
                assertStackConsistent(out)
            }
        }
    }

    @Test
    fun `rule 3 ignores a builder owned by an app or SDK type`() {
        val owner = "com/quickplay/vstb7/player/afc/adsloader/AFCImaAdsLoader\$Builder"
        val type = Hooks.AD_EVENT_LISTENER
        val bytes = fixture {
            visitInsn(Opcodes.ACONST_NULL)
            visitTypeInsn(Opcodes.CHECKCAST, owner)
            visitInsn(Opcodes.ACONST_NULL)
            visitTypeInsn(Opcodes.CHECKCAST, type)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, "setAdEventListener", "(L$type;)L$owner;", false)
            visitInsn(Opcodes.POP)
            visitInsn(Opcodes.RETURN)
        }
        assertSame(bytes, Weaver.transform(bytes, none))
    }

    @Test
    fun `weaving twice changes nothing the second time`() {
        val once = Weaver.transform(fixture { buildPlayer(this) }, none)
        val twice = Weaver.transform(once, none)
        assertSame(once, twice)
        assertEquals(1, calls(twice).count { it == "$facade.onPlayerBuilt" })
        assertEquals(1, calls(twice).count { it == "$facade.onBuilderContext" })
    }

    @Test
    fun `a class without a matching call is returned byte for byte`() {
        val plain = fixture {
            visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "gc", "()V", false)
            visitInsn(Opcodes.RETURN)
        }
        assertSame(plain, Weaver.transform(plain, none))
        assertArrayEquals(plain, Weaver.transform(plain, none))
    }

    @Test
    fun `the profiler's own classes are never woven`() {
        val own = fixture(className = "com/exoplayerprofiler/internal/ads/ImaAdObserver") { buildPlayer(this) }
        assertSame(own, Weaver.transform(own, none))
    }

    @Test
    fun `an app package that shares the name prefix is woven`() {
        val demo = Weaver.transform(fixture(className = "com/exoplayerprofiler/demo/DemoActivity") { buildPlayer(this) }, none)
        assertTrue("$facade.onPlayerBuilt" in calls(demo))
        val facadeClass = fixture(className = "com/exoplayerprofiler/ExoPlayerProfiler") { buildPlayer(this) }
        assertSame(facadeClass, Weaver.transform(facadeClass, none))
    }

    @Test
    fun `max stack grows for a woven method`() {
        val before = node(fixture { buildPlayer(this) }).methods.first { it.name == "run" }.maxStack
        val after = node(Weaver.transform(fixture { buildPlayer(this) }, none)).methods.first { it.name == "run" }.maxStack
        assertTrue("$after > $before", after >= before + 1)
    }

    @Test
    fun `caller matcher semantics`() {
        val m = CallerMatcher(listOf("a.b.C", "x.y.*", "p.Q#m"))
        assertTrue(m.excludes("a/b/C", "any"))
        assertTrue(m.excludes("x/y/Z", "any"))
        assertTrue(m.excludes("x/y/deep/Z", "any"))
        assertTrue(m.excludes("p/Q", "m"))
        assertTrue(!m.excludes("p/Q", "other"))
        assertTrue(!m.excludes("a/b/CD", "any"))
        assertTrue(!m.excludes("x/yy/Z", "any"))
    }

    @Suppress("unused")
    private fun MethodNode.unused() = Unit
}
