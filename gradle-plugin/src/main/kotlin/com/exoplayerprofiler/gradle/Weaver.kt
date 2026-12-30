package com.exoplayerprofiler.gradle

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode

/** Names the woven calls and the Media3 and IMA call sites they are matched against. Never app types. */
internal object Hooks {
    const val FACADE = "com/exoplayerprofiler/ExoPlayerProfiler"
    private const val OWN_PACKAGE = "com/exoplayerprofiler/"

    /**
     * The profiler library's own classes (the root package and `internal`) are never woven: their IMA
     * listener registrations must not recurse. Other packages under the same name, such as an app's
     * `com.exoplayerprofiler.demo`, are ordinary app code.
     */
    fun isOwnClass(internalName: String): Boolean =
        internalName.startsWith(OWN_PACKAGE) &&
            (internalName.indexOf('/', OWN_PACKAGE.length) < 0 || internalName.startsWith("${OWN_PACKAGE}internal/"))
    /** Marks a class that was already woven, so a second pass changes nothing. */
    const val MARKER = "Lcom/exoplayerprofiler/internal/Woven;"

    const val EXO_BUILDER = "androidx/media3/exoplayer/ExoPlayer\$Builder"
    const val EXO_PLAYER_DESC = "Landroidx/media3/exoplayer/ExoPlayer;"
    const val CONTEXT_DESC = "Landroid/content/Context;"

    private const val IMA = "com/google/ads/interactivemedia/v3/api/"
    const val AD_EVENT_LISTENER = "${IMA}AdEvent\$AdEventListener"
    const val AD_ERROR_LISTENER = "${IMA}AdErrorEvent\$AdErrorListener"
    val IMA_MANAGERS = setOf("${IMA}AdsManager", "${IMA}StreamManager", "${IMA}BaseManager")
    const val IMA_ADS_LOADER = "${IMA}AdsLoader"

    /** Media3 builders that take one ad listener each. */
    val MEDIA3_IMA_BUILDERS = setOf(
        "androidx/media3/exoplayer/ima/ImaAdsLoader\$Builder",
        "androidx/media3/exoplayer/ima/ImaServerSideAdInsertionMediaSource\$AdsLoader\$Builder",
    )
}

/**
 * Callers excluded from rule 1 (player selection). A pattern is a class name (`a.b.C`), a package
 * prefix (`a.b.*`), or a method (`a.b.C#method`). Dots and slashes are both accepted.
 */
internal class CallerMatcher(patterns: Collection<String>) {
    private val exact = HashSet<String>()
    private val prefixes = ArrayList<String>()
    private val methods = HashSet<String>()

    init {
        for (raw in patterns) {
            val p = raw.trim().replace('.', '/')
            if (p.isEmpty()) continue
            when {
                p.contains('#') -> methods += p
                p.endsWith("/*") -> prefixes += p.removeSuffix("*")
                else -> exact += p
            }
        }
    }

    fun excludes(className: String, methodName: String): Boolean =
        className in exact || "$className#$methodName" in methods || prefixes.any { className.startsWith(it) }
}

/**
 * Inserts the profiler calls. Rules match by owner, name and descriptor of Media3 and IMA APIs, so a
 * rename inside a library that calls those APIs does not matter.
 *
 * 1. After `ExoPlayer.Builder.build()`: `ExoPlayerProfiler.onPlayerBuilt(player)` (unless the caller is excluded).
 *    Before any `ExoPlayer.Builder` constructor whose first parameter is a Context: `onBuilderContext(context)`.
 * 2. Before an IMA `addAdEventListener`/`addAdErrorListener` or `removeAdEventListener`/
 *    `removeAdErrorListener` on an `AdsManager`, `StreamManager` or `AdsLoader`: the listener
 *    argument is wrapped, so the registered list holds exactly one entry per app registration, in
 *    the original order. Appending a profiler listener instead would change that list, and an app
 *    that removes itself from inside IMA's dispatch callback then throws
 *    `ConcurrentModificationException` when IMA's iterator reaches the profiler entry after it.
 * 3. Before a Media3 IMA builder's `setAdEventListener`/`setAdErrorListener`: the argument is wrapped.
 */
internal object Weaver {

    /** Weaves [node] in place. Returns how many calls were inserted; 0 leaves the node untouched. */
    fun weave(node: ClassNode, matcher: CallerMatcher): Int {
        if (Hooks.isOwnClass(node.name)) return 0
        if (node.invisibleAnnotations?.any { it.desc == Hooks.MARKER } == true) return 0
        var total = 0
        for (method in node.methods) total += weaveMethod(node.name, method, matcher)
        if (total > 0) {
            val marker = AnnotationNode(Hooks.MARKER)
            node.invisibleAnnotations = (node.invisibleAnnotations ?: ArrayList()).also { it.add(marker) }
        }
        return total
    }

    private fun weaveMethod(owner: String, method: MethodNode, matcher: CallerMatcher): Int {
        var count = 0
        val insns = method.instructions
        // Locals added by hookContext start above the method's own, and every call site can reuse them.
        val ownLocals = method.maxLocals
        var usedLocals = ownLocals
        for (insn in insns.toArray()) {
            if (insn !is MethodInsnNode) continue
            val op = insn.opcode
            when {
                // Rule 1: the player the builder returns.
                op == Opcodes.INVOKEVIRTUAL && insn.owner == Hooks.EXO_BUILDER && insn.name == "build" &&
                    insn.desc == "()${Hooks.EXO_PLAYER_DESC}" -> {
                    if (matcher.excludes(owner, method.name)) continue
                    val dup = InsnNode(Opcodes.DUP)
                    insns.insert(insn, dup)
                    insns.insert(dup, invoke("onPlayerBuilt", "(${Hooks.EXO_PLAYER_DESC})V"))
                    count++
                }
                // Rule 1 (context): the application context for the lazy install.
                // The Builder's own constructors delegate to each other; only outside callers are hooked.
                op == Opcodes.INVOKESPECIAL && insn.owner == Hooks.EXO_BUILDER && insn.name == "<init>" &&
                    owner != Hooks.EXO_BUILDER && insn.desc.startsWith("(${Hooks.CONTEXT_DESC}") -> {
                    method.maxLocals = ownLocals
                    hookContext(method, insn)
                    usedLocals = maxOf(usedLocals, method.maxLocals)
                    count++
                }
                // Rule 2: IMA registrations and removals. Stack is [receiver, listener]; the
                // listener on top is replaced by its wrapper before the call, so the entry IMA
                // stores (or removes) is the wrapper and no extra entry is ever appended.
                (op == Opcodes.INVOKEINTERFACE || op == Opcodes.INVOKEVIRTUAL) && isImaRegistration(insn) -> {
                    val (wrap, type) = imaWrap(insn) ?: continue
                    val call = invoke(wrap, "(Ljava/lang/Object;)Ljava/lang/Object;")
                    insns.insertBefore(insn, call)
                    insns.insert(call, TypeInsnNode(Opcodes.CHECKCAST, type))
                    count++
                }
                // Rule 3: Media3 IMA builders. The listener on the stack top is replaced by the wrapper.
                op == Opcodes.INVOKEVIRTUAL && insn.owner in Hooks.MEDIA3_IMA_BUILDERS -> {
                    val (wrap, type) = when {
                        insn.name == "setAdEventListener" && insn.desc.startsWith("(L${Hooks.AD_EVENT_LISTENER};)") ->
                            "wrapAdEventListener" to Hooks.AD_EVENT_LISTENER
                        insn.name == "setAdErrorListener" && insn.desc.startsWith("(L${Hooks.AD_ERROR_LISTENER};)") ->
                            "wrapAdErrorListener" to Hooks.AD_ERROR_LISTENER
                        else -> continue
                    }
                    val call = invoke(wrap, "(Ljava/lang/Object;)Ljava/lang/Object;")
                    insns.insertBefore(insn, call)
                    insns.insert(call, TypeInsnNode(Opcodes.CHECKCAST, type))
                    count++
                }
            }
        }
        method.maxLocals = usedLocals
        // The builder hook DUPs one slot; the wrap hooks are stack-neutral. Overestimating
        // maxStack is safe, so two spare slots cover every woven shape.
        if (count > 0) method.maxStack += 2
        return count
    }

    /**
     * Calls `onBuilderContext` with the first constructor argument. The arguments after it are moved
     * into new locals and loaded back, so the stack reaches the constructor unchanged.
     */
    private fun hookContext(method: MethodNode, constructor: MethodInsnNode) {
        val rest = Type.getArgumentTypes(constructor.desc).drop(1)
        val code = InsnList()
        var slot = method.maxLocals
        val slots = IntArray(rest.size)
        for (i in rest.indices.reversed()) {
            slots[i] = slot
            code.add(VarInsnNode(rest[i].getOpcode(Opcodes.ISTORE), slot))
            slot += rest[i].size
        }
        code.add(InsnNode(Opcodes.DUP))
        code.add(invoke("onBuilderContext", "(${Hooks.CONTEXT_DESC})V"))
        for (i in rest.indices) code.add(VarInsnNode(rest[i].getOpcode(Opcodes.ILOAD), slots[i]))
        method.instructions.insertBefore(constructor, code)
        method.maxLocals = slot
    }

    private fun isImaRegistration(insn: MethodInsnNode): Boolean = imaWrap(insn) != null

    /**
     * The wrapper to apply to an IMA listener argument, or null when [insn] is not an IMA
     * registration or removal. Removals are wrapped exactly like registrations, so the wrapper
     * handed to `remove...` is the same instance that was registered.
     */
    private fun imaWrap(insn: MethodInsnNode): Pair<String, String>? {
        val event = (insn.name == "addAdEventListener" || insn.name == "removeAdEventListener") &&
            insn.desc == "(L${Hooks.AD_EVENT_LISTENER};)V"
        val error = (insn.name == "addAdErrorListener" || insn.name == "removeAdErrorListener") &&
            insn.desc == "(L${Hooks.AD_ERROR_LISTENER};)V"
        return when (insn.owner) {
            in Hooks.IMA_MANAGERS -> when {
                event -> "wrapAdEventListener" to Hooks.AD_EVENT_LISTENER
                error -> "wrapAdErrorListener" to Hooks.AD_ERROR_LISTENER
                else -> null
            }
            Hooks.IMA_ADS_LOADER -> if (error) "wrapAdErrorListener" to Hooks.AD_ERROR_LISTENER else null
            else -> null
        }
    }

    private fun invoke(name: String, desc: String) = MethodInsnNode(Opcodes.INVOKESTATIC, Hooks.FACADE, name, desc, false)

    /** Byte-level entry used by tests and tools: unchanged input is returned as the same array. */
    fun transform(bytes: ByteArray, matcher: CallerMatcher): ByteArray {
        val node = ClassNode()
        ClassReader(bytes).accept(node, 0)
        if (weave(node, matcher) == 0) return bytes
        val writer = ClassWriter(0)
        node.accept(writer)
        return writer.toByteArray()
    }

    /** Descriptor helper for tests. */
    fun returnType(desc: String): String = Type.getReturnType(desc).descriptor
}
