package app.crimera.patches.twitter.timeline.emptyExplorePage

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.matchSingle
import app.xposed.patches.twitter.Constants.COMPATIBILITY_NEW_X
import app.xposed.patches.twitter.Constants.EXTENSION_PATH
import app.xposed.patches.twitter.util.instructionList
import com.android.tools.smali.dexlib2.Opcode

private object FragmentPerformViewCreatedFingerprint : Fingerprint(
    definingClass = "Landroidx/fragment/app/Fragment;",
    name = "performViewCreated",
    returnType = "V",
)

@Suppress("unused")
val emptyExplorePagePatch =
    bytecodePatch(
        name = "Empty explore page",
        description = "Explore page shows only the search bar (no trends, no Posts For You)",
    ) {
        compatibleWith(COMPATIBILITY_NEW_X)
        extendWith(EXTENSION_PATH)

        execute {
            val method = FragmentPerformViewCreatedFingerprint.matchSingle().method
            val returnIndex = method.instructionList.indexOfLast { it.opcode == Opcode.RETURN_VOID }

            method.addInstructions(
                returnIndex,
                """
                iget-object v0, p0, Landroidx/fragment/app/Fragment;->mView:Landroid/view/View;
                invoke-static { p0, v0 }, Lapp/morphe/extension/twitter/patches/ExplorePage;->onViewCreated(Ljava/lang/Object;Landroid/view/View;)V
                """.trimIndent(),
            )
        }
    }
//Releases
