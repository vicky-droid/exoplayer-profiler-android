package com.exoplayerprofiler.gradle

import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode

/** AGP entry for [Weaver]. Registered per enabled variant by [ExoPlayerProfilerPlugin]. */
public abstract class ProfilerAsmFactory : AsmClassVisitorFactory<ProfilerAsmFactory.Params> {

    public interface Params : InstrumentationParameters {
        @get:Input
        public val excludeCallers: ListProperty<String>
    }

    override fun createClassVisitor(classContext: ClassContext, nextClassVisitor: ClassVisitor): ClassVisitor =
        WeavingClassVisitor(nextClassVisitor, CallerMatcher(parameters.get().excludeCallers.get()))

    override fun isInstrumentable(classData: ClassData): Boolean =
        !Hooks.isOwnClass(classData.className.replace('.', '/'))
}

/** Collects the class, weaves it, and replays it into the next visitor. */
internal class WeavingClassVisitor(
    private val next: ClassVisitor,
    private val matcher: CallerMatcher,
) : ClassNode(Opcodes.ASM9) {
    override fun visitEnd() {
        super.visitEnd()
        Weaver.weave(this, matcher)
        accept(next)
    }
}
