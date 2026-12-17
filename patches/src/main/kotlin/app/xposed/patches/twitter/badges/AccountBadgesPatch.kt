package app.xposed.patches.twitter.badges

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.Match
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.matchSingle
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import app.xposed.patches.twitter.Constants.BRIDGE_CLASS
import app.xposed.patches.twitter.Constants.COMPATIBILITY_NEW_X
import app.xposed.patches.twitter.Constants.EXTENSION_PATH
import app.xposed.patches.twitter.Constants.HOOKS_CLASS
import app.xposed.patches.twitter.Constants.bundleVersion
import app.xposed.patches.twitter.Constants.requireMinVersion
import app.xposed.patches.twitter.util.clearBitsSmali
import app.xposed.patches.twitter.util.composableParameter
import app.xposed.patches.twitter.util.descriptor
import app.xposed.patches.twitter.util.field
import app.xposed.patches.twitter.util.instructionList
import app.xposed.patches.twitter.util.methodRef
import app.xposed.patches.twitter.util.parameterRegister
import app.xposed.patches.twitter.util.replaceStub
import app.xposed.patches.twitter.util.replaceStubWithString
import app.xposed.patches.twitter.util.requireLocals
import app.xposed.patches.twitter.util.single
import app.xposed.patches.twitter.util.toJavaClassName
import app.xposed.patches.twitter.util.toStringFields
import app.xposed.patches.twitter.util.toStringFieldsOf
import app.xposed.patches.twitter.util.typeRef
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Field
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private val Method.types get() = parameterTypes.map { it.toString() }
private val Method.isStatic get() = AccessFlags.STATIC.isSet(accessFlags)
private val Field.isStatic get() = AccessFlags.STATIC.isSet(accessFlags)

/** The User interface of X's models. */
internal class UserModel(val type: String, val screenName: MethodReference, val getId: MethodReference, val idValue: FieldReference)

/** Renamed Jetpack Compose members the bridge calls. */
private class ComposeModel(
    val emptyModifier: FieldReference,
    val size: MethodReference,
    val clickable: MethodReference,
    val drawWithContent: MethodReference,
    val drawScope: String,
    val drawContent: MethodReference,
    val canvasDrawScopeField: FieldReference,
    val drawParamsField: FieldReference,
    val canvasField: FieldReference,
    val sizeField: FieldReference,
    val androidCanvasField: FieldReference,
    val intState: String,
    val intStateInit: Method,
    val intStateGet: Method,
    val intStateSet: Method,
)

/** X's name row and the Affiliate badge composable inside it. */
private class BadgeModel(
    val itemType: String,
    val itemConstructor: MethodReference,
    val description: FieldReference,
    val url: FieldReference,
    val composable: Match,
    val imageBitmap: String,
    val bitmapPainter: MethodReference,
    val image: MethodReference,
    val listType: String,
    val toImmutableList: MethodReference,
    /** A new empty list of [listType]: kotlinx.collections.immutable's small vector. */
    val emptyList: MethodReference,
    /** Name rows, each with the index of its handle parameter, or null for rows without a handle. */
    val nameRows: List<Pair<Method, Int?>>,
)

@Suppress("unused")
val accountBadgesPatch = bytecodePatch(
    name = "Account location badges",
    description = "Shows X-Posed style country badges next to names, in profile and chat headers, and highlights " +
        "or hides posts from chosen countries, without reporting passive engagement with them. " +
        "Data comes from the X-Posed community cache, falling back to X's \"About this account\". " +
        "Tap a badge for account details and settings. Posts can be shared as images.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_NEW_X)

    extendWith(EXTENSION_PATH)

    execute {
        requireMinVersion(packageMetadata.versionName)

        val user = resolveUser()
        val compose = resolveCompose()
        val badges = resolveBadges()

        writeBridge(compose, badges)
        writeAboutApiSpec()
        writeClientEventSpec()
        bundleVersion()?.let { replaceStubWithString(HOOKS_CLASS, "version", it) }

        ApplicationOnCreateFingerprint.matchSingle().method.addInstructions(
            0,
            "invoke-static/range { p0 .. p0 }, $HOOKS_CLASS->onApplicationCreate(Landroid/app/Application;)V",
        )

        // Every GraphQL client X creates is handed over; the latest is used.
        GraphqlApiFingerprint.matchAll().first().classDef.methods.filter { it.name == "<init>" }.forEach { constructor ->
            constructor.instructions
                .mapIndexedNotNull { i, instruction -> i.takeIf { instruction.opcode == Opcode.RETURN_VOID } }
                .reversed()
                .forEach {
                    constructor.addInstructions(it, "invoke-static/range { p0 .. p0 }, $HOOKS_CLASS->onGraphqlApi(Ljava/lang/Object;)V")
                }
        }

            EventReporterFingerprint.matchAll().firstOrNull()?.method?.apply {
            requireLocals(1)
            addInstructionsWithLabels(
                0,
                """
                move-object/16 v0, ${parameterRegister(0)}
                invoke-static { v0 }, $HOOKS_CLASS->shouldDropEvent(Ljava/lang/Object;)Z
                move-result v0
                if-eqz v0, :xposed_original
                return-void
                """,
                ExternalLabel("xposed_original", getInstruction(0)),
            )
        }

        // Name rows: (name, ..., badges, ..., "@handle", ...), or without a handle, as in the profile
        // header. Our item is appended to badges; rows without a handle are known by their list.
        badges.nameRows.forEach { (nameRow, handleIndex) ->
            val badgesIndex = nameRow.types.indexOf(badges.listType)
            mutableMethodOf(nameRow).apply {
                replaceComposableArgument(
                    nameRow,
                    badgesIndex,
                    """
                    ${if (handleIndex != null) "move-object/16 v0, ${parameterRegister(handleIndex)}" else "const/4 v0, 0x0"}
                    move-object/16 v1, ${parameterRegister(badgesIndex)}
                    invoke-static { v0, v1 }, $HOOKS_CLASS->onNameRow(Ljava/lang/String;Ljava/lang/Object;)Ljava/lang/Object;
                    move-result-object v0
                    if-eq v0, v1, :xposed_original
                    check-cast v0, ${badges.listType}
                    """,
                )
            }
        }
        hookInlineBadges(badges.nameRows.map { it.first }, badges.itemType, badges.url)

        // Whose each badge list is, and the post of each post header's list.
        val rowClass = badges.composable.originalClassDef
        val builders = hookBadgeBuilder(user.type, rowClass, badges.listType, badges.toImmutableList)
        hookPostHeaders(user.type, rowClass, builders)
        hookQuoteComposer()

        // Affiliate badge: (item, bitmap, modifier, size, composer, changed). Ours are drawn by the extension.
        badges.composable.method.apply {
            requireLocals(4)
            addInstructionsWithLabels(
                0,
                """
                move-object/16 v0, ${parameterRegister(0)}
                iget-object v1, v0, ${badges.url.descriptor}
                iget-object v0, v0, ${badges.description.descriptor}
                move/16 v2, ${parameterRegister(3)}
                move-object/16 v3, ${parameterRegister(4)}
                invoke-static { v1, v0, v2, v3 }, $HOOKS_CLASS->drawBadge(Ljava/lang/String;Ljava/lang/String;FLjava/lang/Object;)Z
                move-result v0
                if-eqz v0, :xposed_original
                return-void
                """,
                ExternalLabel("xposed_original", getInstruction(0)),
            )
        }

        // Posts: (post, authorAppealPivot, ..., modifier, composer, changed). This one draws only
        // the opened (focal) post of a conversation; timeline posts use the layouts below.
        val post = AvailablePostToStringFingerprint.matchSingle()
        val postFields = toStringFields(post.originalMethod)
        val author = postFields.field("AvailablePost", "author", user.type)
        val appealPivot = postFields.field("AvailablePost", "authorAppealPivot")
        writeModelBridge(user, post.originalClassDef, postFields)
        hookPostAuthorBadges(author, builders)
        hookTimelineProfiles(MinimalUserToStringFingerprint.matchSingle().originalClassDef.type)
        Fingerprint(
            isStatic = true,
            returnType = "V",
            custom = { method, _ ->
                val types = method.types
                types.size > 2 && types[0] == post.originalClassDef.type && types[1] == appealPivot.type &&
                    types.count { it == MODIFIER } == 1 && COMPOSER in types
            },
        ).matchSingle().let { match ->
            requireFocalPost(match.originalMethod, appealPivot.type)
            match.method.hookFilteredComposable(
                match.originalMethod,
                "move-object/16 v1, ${match.method.parameterRegister(0)}\niget-object v0, v1, ${author.descriptor}",
                focal = true,
            )
        }

        // Replies and condensed posts: layouts that start with the post and draw the
        // (time, author, ...) header, which reaches a name row through the row class.
        val rowType = rowClass.type
        val headers = Fingerprint(
            isStatic = true,
            returnType = "V",
            custom = { method, classDef ->
                val types = method.types
                classDef.type != rowType && types.size > 2 && types[0].endsWith("Instant;") &&
                    types[1] == user.type && COMPOSER in types &&
                    method.instructionList.any { it.methodRef?.definingClass == rowType }
            },
        ).matchAll().map { it.originalMethod.descriptor }.toSet()
        if (headers.isEmpty()) throw PatchException("No post header composable found")
        val headerLayouts = Fingerprint(
            isStatic = true,
            returnType = "V",
            custom = { method, _ ->
                val types = method.types
                types.isNotEmpty() && types[0] == post.originalClassDef.type &&
                    types.count { it == MODIFIER } == 1 && COMPOSER in types &&
                    method.instructionList.any { it.methodRef?.descriptor in headers }
            },
        ).matchAll()
        if (headerLayouts.isEmpty()) throw PatchException("No reply post layout found")
        headerLayouts.forEach { match ->
            match.method.hookFilteredComposable(
                match.originalMethod,
                "move-object/16 v1, ${match.method.parameterRegister(0)}\niget-object v0, v1, ${author.descriptor}",
            )
        }

        // Quote cards: one dispatcher calls the compact or the media layout, which take the same data.
        // It only highlights; hiding a quote happens in its item (hookQuotePlaceholder), so the
        // card's border goes too and quotes in the composer, Grok and Spaces stay visible.
        val quoteLayouts = Fingerprint(
            isStatic = true,
            returnType = "V",
            custom = { method, _ ->
                val types = method.types
                types.windowed(3).any { it[0] == user.type && it[1].endsWith("Instant;") && it[2] == STRING } &&
                    types.count { it == MODIFIER } == 1 && COMPOSER in types
            },
        ).matchAll()
        quoteLayouts.filter { layout ->
            quoteLayouts.any { other ->
                other !== layout && layout.originalMethod.instructionList.any {
                    it.methodRef?.descriptor == other.originalMethod.descriptor
                }
            }
        }.single("quote card dispatcher").let { match ->
            val types = match.method.types
            // A quote has no AvailablePost of its own; its language is left to the enclosing post.
            match.method.hookFilteredComposable(
                match.originalMethod,
                "move-object/16 v0, ${match.method.parameterRegister(types.indexOf(user.type))}\nconst/4 v1, 0x0",
            )
        }
        hookQuotePlaceholder(post, author, compose.emptyModifier, headerLayouts.map { it.originalMethod })
        writeListTimeline()

        // People lists: the item of a timeline user renders the whole row, avatar to divider,
        // in its (scope, isLast, padding, modifier, composer, changed) method. Rows are only
        // highlighted. The follow button is null only on the signed-in account's own row.
        val timelineUser = TimelineUserStateToStringFingerprint.matchSingle()
        val timelineUserFields = toStringFields(timelineUser.originalMethod)
        val rowUser = timelineUserFields.field("TimelineUserState", "user", user.type)
        val followButton = timelineUserFields.field("TimelineUserState", "followButton")
        requirePublic(rowUser, followButton)
        val personRow = timelineUser.originalClassDef.methods.filter { method ->
            val types = method.types
            !method.isStatic && method.returnType == "V" && types.count { it == MODIFIER } == 1 &&
                types.count { it == COMPOSER } == 1 && types.last() == "I"
        }.single("row composable of ${timelineUser.originalClassDef.type}")
        fun hookPersonRow(method: Method, loadTimelineUser: String) = mutableMethodOf(method).apply {
            val modifierIndex = method.types.indexOf(MODIFIER)
            replaceComposableArgument(
                method,
                modifierIndex,
                """
                $loadTimelineUser
                iget-object v0, v1, ${followButton.descriptor}
                if-eqz v0, :xposed_original
                iget-object v0, v1, ${rowUser.descriptor}
                if-eqz v0, :xposed_original
                move-object/16 v1, ${parameterRegister(modifierIndex)}
                invoke-static { v0, v1 }, $HOOKS_CLASS->onPersonRow(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v0
                if-eq v0, v1, :xposed_original
                check-cast v0, $MODIFIER
                """,
            )
        }
        hookPersonRow(personRow, "move-object/16 v1, p0")

        // List members wrap the same item and render it with a row method of the same shape.
        val listMember = ListMembersUserStateToStringFingerprint.matchSingle()
        val memberItem = toStringFields(listMember.originalMethod)
            .field("ListMembersTimelineUserState", "timelineUserState", timelineUser.originalClassDef.type)
        requirePublic(memberItem)
        hookPersonRow(
            listMember.originalClassDef.methods.filter { !it.isStatic && it.types == personRow.types && it.returnType == "V" }
                .single("row composable of ${listMember.originalClassDef.type}"),
            "move-object/16 v1, p0\niget-object v1, v1, ${memberItem.descriptor}\nif-eqz v1, :xposed_original",
        )
    }
}

private fun MutableMethod.hookFilteredComposable(original: Method, load: String, focal: Boolean = false) {
    val types = original.types
    val modifierIndex = types.indexOf(MODIFIER)
    val composerIndex = types.indexOf(COMPOSER)
    val paddingIndex = types.indexOfFirst { it.startsWith(LAYOUT_PACKAGE) }
    replaceComposableArgument(
        original,
        modifierIndex,
        """
        $load
        if-eqz v0, :xposed_original
        move-object/16 v2, ${parameterRegister(modifierIndex)}
        move-object/16 v3, ${parameterRegister(composerIndex)}
        ${if (paddingIndex >= 0) "move-object/16 v4, ${parameterRegister(paddingIndex)}" else "const/4 v4, 0x0"}
        const/4 v5, ${if (focal) "0x1" else "0x0"}
        invoke-static/range { v0 .. v5 }, $HOOKS_CLASS->onPost(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Z)Ljava/lang/Object;
        move-result-object v0
        sget-object v1, $HOOKS_CLASS->HIDE:Ljava/lang/Object;
        if-ne v0, v1, :xposed_show
        return-void
        :xposed_show
        if-eq v0, v2, :xposed_original
        check-cast v0, $MODIFIER
        """,
        locals = 6,
    )
}

private fun MutableMethod.replaceComposableArgument(original: Method, index: Int, compute: String, locals: Int = 3) {
    requireLocals(maxOf(locals, 3))
    val parameter = original.composableParameter(index)
    addInstructionsWithLabels(
        0,
        """
        $compute
        move-object/16 ${parameterRegister(index)}, v0
        ${clearBitsSmali(parameter.changed, "v1", "v2")}
        ${clearBitsSmali(parameter.default, "v1", "v2")}
        """,
        ExternalLabel("xposed_original", getInstruction(0)),
    )
}

internal fun BytecodePatchContext.mutableMethodOf(method: Method): MutableMethod =
    mutableClassDefBy(method.definingClass).methods.first { it.name == method.name && it.types == method.types && it.returnType == method.returnType }

internal fun BytecodePatchContext.instanceField(classType: String, what: String, predicate: (Field) -> Boolean): Field =
    classDefBy(classType).fields.filter { !it.isStatic && predicate(it) }.single(what)

/** Code we add runs in other classes, so everything it touches must be public. */
internal fun BytecodePatchContext.requirePublic(vararg members: Any) {
    fun makePublic(flags: Int): Int =
        (flags and (AccessFlags.PRIVATE.value or AccessFlags.PROTECTED.value).inv()) or AccessFlags.PUBLIC.value

    fun requireClass(type: String) {
        if (!type.startsWith("L")) return
        if (classDefByOrNull(type) == null) return
        val mutableClass = mutableClassDefBy(type)
        if (!AccessFlags.PUBLIC.isSet(mutableClass.accessFlags)) {
            mutableClass.accessFlags = makePublic(mutableClass.accessFlags)
        }
    }

    members.forEach { member ->
        when (member) {
            is String -> requireClass(member)
            is FieldReference -> {
                requireClass(member.definingClass)
                val field = mutableClassDefBy(member.definingClass).fields.first { it.name == member.name && it.type == member.type }
                if (!AccessFlags.PUBLIC.isSet(field.accessFlags)) {
                    field.accessFlags = makePublic(field.accessFlags)
                }
            }

            is MethodReference -> {
                requireClass(member.definingClass)
                val method = mutableClassDefBy(member.definingClass).methods.firstOrNull {
                    it.name == member.name && it.types == member.parameterTypes.map(CharSequence::toString) && it.returnType == member.returnType
                } ?: throw PatchException("${member.descriptor} not found")
                if (!AccessFlags.PUBLIC.isSet(method.accessFlags)) {
                    method.accessFlags = makePublic(method.accessFlags)
                }
            }
        }
    }
}

private fun BytecodePatchContext.resolveUser(): UserModel {
    val handle = UserHandleFingerprint.matchSingle()
    val userClass = handle.originalClassDef
    val screenName = handle.originalMethod.instructionList.first().methodRef!!
    val getId = userClass.methods.first { it.name == "getId" && it.parameterTypes.isEmpty() }
    val idValue = instanceField(getId.returnType, "long id field of ${getId.returnType}") { it.type == "J" }
    requirePublic(screenName, getId, idValue)
    return UserModel(userClass.type, screenName, getId, idValue)
}

private fun BytecodePatchContext.resolveCompose(): ComposeModel {
    val emptyModifierClass = EmptyModifierToStringFingerprint.matchSingle().originalClassDef
    val emptyModifier = emptyModifierClass.fields.filter { it.isStatic && it.type == emptyModifierClass.type }.single("Modifier.Companion")
    val size = SizeModifierFingerprint.matchSingle().originalMethod
    val clickable = ClickableModifierFingerprint.matchSingle().originalMethod

    var withContent: Method? = null
    var withContentScope: String? = null
    var drawContent: MethodReference? = null
    DrawModifierFactoryFingerprint.matchAll().forEach { factory ->
        val element = factory.originalMethod.instructionList.firstOrNull { it.opcode == Opcode.NEW_INSTANCE }?.typeRef ?: return@forEach
        val elementClass = classDefBy(element)
        if (elementClass.methods.none { it.name == "<init>" && it.types == listOf(FUNCTION1) }) return@forEach
        val node = elementClass.methods.filter { it.parameterTypes.isEmpty() && it.returnType.startsWith("L") && it.name != "toString" }
            .firstNotNullOfOrNull { create -> create.instructionList.firstOrNull { it.opcode == Opcode.NEW_INSTANCE }?.typeRef } ?: return@forEach
        classDefBy(node).methods.filter { it.returnType == "V" && it.parameterTypes.size == 1 }.forEach { draw ->
            val instructions = draw.instructionList.filter { it.opcode != Opcode.NOP }
            val invokesLambda = instructions.getOrNull(1)?.methodRef?.let { it.definingClass == FUNCTION1 && it.name == "invoke" } == true
            if (instructions.firstOrNull()?.opcode != Opcode.IGET_OBJECT || !invokesLambda) return@forEach
            when (instructions.map { it.opcode }) {
                listOf(Opcode.IGET_OBJECT, Opcode.INVOKE_INTERFACE, Opcode.RETURN_VOID) -> {
                    if (withContent != null) throw PatchException("Two drawWithContent factories: ${withContent!!.descriptor}, ${factory.originalMethod.descriptor}")
                    withContent = factory.originalMethod
                    withContentScope = draw.types[0]
                }

                listOf(Opcode.IGET_OBJECT, Opcode.INVOKE_INTERFACE, Opcode.INVOKE_VIRTUAL, Opcode.RETURN_VOID) -> {
                    val call = instructions[2].methodRef!!
                    if (call.definingClass == draw.types[0] && call.parameterTypes.isEmpty() && call.returnType == "V") drawContent = call
                }
            }
        }
    }
    val drawScope = withContentScope ?: throw PatchException("Modifier.drawWithContent not found")
    val content = drawContent ?: throw PatchException("ContentDrawScope.drawContent not found")
    if (content.definingClass != drawScope) throw PatchException("drawBehind and drawWithContent use different scopes")

    val drawParams = DrawParamsToStringFingerprint.matchSingle()
    val drawParamsType = drawParams.originalClassDef.type
    val drawParamsFields = toStringFields(drawParams.originalMethod)
    val canvasField = drawParamsFields.field("DrawParams", "canvas")
    val sizeField = drawParamsFields.field("DrawParams", "size", "J")
    val canvasDrawScopeField = instanceField(drawScope, "CanvasDrawScope field") { field ->
        classDefByOrNull(field.type)?.fields?.any { !it.isStatic && it.type == drawParamsType } == true
    }
    val drawParamsField = instanceField(canvasDrawScopeField.type, "DrawParams field") { it.type == drawParamsType }

    val androidCanvases = mutableListOf<ClassDef>()
    classDefForEach { classDef ->
        if (classDef.type.startsWith("Landroidx/compose/ui/graphics/") && canvasField.type in classDef.interfaces &&
            classDef.fields.any { !it.isStatic && it.type == "Landroid/graphics/Canvas;" }
        ) {
            androidCanvases += classDef
        }
    }
    val androidCanvas = androidCanvases.single("AndroidCanvas")
    val androidCanvasField = androidCanvas.fields.filter { !it.isStatic && it.type == "Landroid/graphics/Canvas;" }.single("AndroidCanvas.nativeCanvas")

    val intStateBase = MutableIntStateToStringFingerprint.matchSingle().originalClassDef
    val intState = if (intStateBase.methods.any { it.name == "<init>" }) {
        intStateBase
    } else {
        var subClass: com.android.tools.smali.dexlib2.iface.ClassDef? = null
        classDefForEach { classDef ->
            if (classDef.superclass == intStateBase.type && classDef.methods.any { it.name == "<init>" }) {
                subClass = classDef
            }
        }
        subClass ?: throw PatchException("${intStateBase.type} and its subclasses have no constructor")
    }

    val intStateInit = intState.methods.firstOrNull {
        it.name == "<init>" && (it.types == listOf("I") || it.types == listOf("Ljava/lang/Integer;") || it.types == listOf("Ljava/lang/Object;"))
    } ?: intState.methods.filter { it.name == "<init>" }.minByOrNull { it.parameterTypes.size }
        ?: throw PatchException("${intState.type} has no constructor")
    val intStateGet = intStateBase.methods.firstOrNull {
        !it.isStatic && it.parameterTypes.isEmpty() && (it.returnType == "I" || it.returnType == "Ljava/lang/Integer;")
    } ?: throw PatchException("${intStateBase.type} has no int getter")
    val intStateSet = intStateBase.methods.firstOrNull {
        !it.isStatic && it.returnType == "V" && (it.types == listOf("I") || it.types == listOf("Ljava/lang/Object;"))
    } ?: throw PatchException("${intStateBase.type} has no int setter")

    requirePublic(
        emptyModifier, size, clickable, withContent!!, drawScope, content, canvasDrawScopeField, drawParamsField,
        canvasField, sizeField, androidCanvas.type, androidCanvasField, intStateBase.type, intState.type, intStateInit, intStateGet, intStateSet,
    )

    return ComposeModel(
        emptyModifier = emptyModifier,
        size = size,
        clickable = clickable,
        drawWithContent = withContent!!,
        drawScope = drawScope,
        drawContent = content,
        canvasDrawScopeField = canvasDrawScopeField,
        drawParamsField = drawParamsField,
        canvasField = canvasField,
        sizeField = sizeField,
        androidCanvasField = androidCanvasField,
        intState = intState.type,
        intStateInit = intStateInit,
        intStateGet = intStateGet,
        intStateSet = intStateSet,
    )
}

private fun BytecodePatchContext.resolveBadges(): BadgeModel {
    val item = AffiliateBadgeToStringFingerprint.matchAll().firstOrNull { match ->
        val fields = runCatching { toStringFields(match.originalMethod) }.getOrNull()
        fields != null && "contentDescription" in fields && "badgeImageUrl" in fields
    } ?: AffiliateBadgeToStringFingerprint.matchAll().first()
    val itemType = item.originalClassDef.type
    val itemFields = toStringFields(item.originalMethod)
    val description = itemFields.field("Affiliate", "contentDescription", STRING)
    val url = itemFields.field("Affiliate", "badgeImageUrl", STRING)
    val itemConstructor = item.originalClassDef.methods.firstOrNull {
        it.name == "<init>" && it.types == listOf(STRING, STRING, "Lcom/x/models/TimelineUrl;")
    } ?: item.originalClassDef.methods.firstOrNull {
        it.name == "<init>" && it.parameterTypes.size >= 2
    } ?: throw PatchException("$itemType has no constructor")

    // Bản X 12.7.1 dùng chữ ký 5 tham số: (Affiliate, Modifier, Float, Composer, Int)
    val composable = Fingerprint(
        isStatic = true,
        returnType = "V",
        parameters = listOf(itemType, MODIFIER, "F", COMPOSER, "I"),
    ).matchSingle()
    val composableMethod = composable.originalMethod

    // Tìm AndroidImageBitmap trực tiếp từ gói androidx/compose/ui/graphics
    var foundImageBitmap: String? = null
    classDefForEach { classDef ->
        if (foundImageBitmap == null &&
            classDef.type.startsWith("Landroidx/compose/ui/graphics/") &&
            classDef.methods.any { it.name == "<init>" && it.types == listOf("Landroid/graphics/Bitmap;") }
        ) {
            foundImageBitmap = classDef.type
        }
    }
    val imageBitmap = foundImageBitmap ?: throw PatchException("AndroidImageBitmap not found")

    // Tìm BitmapPainter trực tiếp từ gói androidx/compose/ui/graphics/painter
    var foundBitmapPainter: Method? = null
    classDefForEach { classDef ->
        if (foundBitmapPainter == null &&
            classDef.type.startsWith("Landroidx/compose/ui/graphics/painter/") &&
            classDef.superclass == "Landroidx/compose/ui/graphics/painter/d;"
        ) {
            foundBitmapPainter = classDef.methods.firstOrNull {
                it.name == "<init>" && it.parameterTypes.size == 1 && it.parameterTypes[0].startsWith("Landroidx/compose/ui/graphics/")
            }
        }
    }
    val bitmapPainter = foundBitmapPainter ?: throw PatchException("BitmapPainter constructor not found")

    // Tìm hàm Image(Painter, contentDescription, Modifier, Alignment, ContentScale, float, ColorFilter, Composer, int, int)
    val painterType = bitmapPainter.parameterTypes[0].let { bitmapPainter.definingClass }
        // Dùng thẳng hàm Coil3 AsyncImage (Lcoil3/compose/w;->b) đã xác nhận có trong X 12.7.1
    val image = Fingerprint(
        isStatic = true,
        returnType = "V",
        custom = { method, classDef ->
            val t = method.types
            classDef.type.startsWith("Lcoil3/compose/") &&
                t.size == 11 && t[0] == "Ljava/lang/Object;" && t[1] == STRING && t[2] == MODIFIER && t[7] == COMPOSER
        },
    ).matchSingle().originalMethod

    val rowClass = composable.originalClassDef
    val badgeRow = rowClass.methods.filter { method ->
        method.isStatic && method.instructionList.any { it.methodRef?.descriptor == composableMethod.descriptor } &&
            method.instructionList.any { it.opcode == Opcode.INSTANCE_OF && it.typeRef == itemType }
    }.single("badge row in ${rowClass.type}")
    val listType = badgeRow.types.filter { type ->
        type.startsWith("L") && classDefByOrNull(type)?.interfaces?.contains("Ljava/util/List;") == true
    }.single("badge list parameter of ${badgeRow.name}")
    fun handleIndex(types: List<String>) = types.indices.firstOrNull { it > 0 && types[it] == STRING }
    val rowPackage = rowClass.type.substringBeforeLast('/')
    val nameRows = Fingerprint(
        isStatic = true,
        custom = { method, classDef ->
            val t = method.types
            classDef.type.substringBeforeLast('/') == rowPackage && t.size > 3 && t[0] == STRING &&
                listType in t && COMPOSER in t &&
                method.instructionList.any { it.methodRef?.descriptor == badgeRow.descriptor }
        },
    ).matchAll().map { it.originalMethod to handleIndex(it.originalMethod.types) }
    if (nameRows.none { it.second != null }) throw PatchException("No name row in ${rowClass.type}")

    val toImmutableList = Fingerprint(
        isStatic = true,
        returnType = listType,
        parameters = listOf("Ljava/lang/Iterable;"),
        custom = { method, _ -> method.instructionList.any { it.opcode == Opcode.INSTANCE_OF && it.typeRef == listType } },
    ).matchSingle().originalMethod

    val vectors = mutableListOf<MethodReference>()
    classDefForEach { classDef ->
        if (listType !in classDef.interfaces || classDef.fields.none { it.isStatic && it.type == classDef.type }) return@classDefForEach
        classDef.methods.firstOrNull { it.name == "<init>" && it.types == listOf("[Ljava/lang/Object;") }?.let { vectors += it }
    }
    val emptyList = vectors.single("array-backed $listType")

    requirePublic(itemType, itemConstructor, description, url, imageBitmap, bitmapPainter, image, listType, toImmutableList, emptyList)
    return BadgeModel(
        itemType = itemType,
        itemConstructor = itemConstructor,
        description = description,
        url = url,
        composable = composable,
        imageBitmap = imageBitmap,
        bitmapPainter = bitmapPainter,
        image = image,
        listType = listType,
        toImmutableList = toImmutableList,
        emptyList = emptyList,
        nameRows = nameRows,
    )
}

private fun BytecodePatchContext.writeBridge(compose: ComposeModel, badges: BadgeModel) {
    fun stub(name: String, locals: Int, smali: String) = replaceStub(BRIDGE_CLASS, name, locals, smali)

    stub(
        "size", 1,
        """
        sget-object v0, ${compose.emptyModifier.descriptor}
        invoke-static { v0, p0, p1 }, ${compose.size.descriptor}
        move-result-object v0
        return-object v0
        """,
    )
    stub(
        "clickable", 7,
        """
        move-object v0, p0
        check-cast v0, $MODIFIER
        const/4 v1, 0x1
        const/4 v2, 0x0
        const/4 v3, 0x0
        const/4 v4, 0x0
        move-object v5, p1
        const/4 v6, 0x0
        invoke-static/range { v0 .. v6 }, ${compose.clickable.descriptor}
        move-result-object v0
        return-object v0
        """,
    )
    stub(
        "drawWithContent", 1,
        """
        if-nez p0, :modifier
        sget-object p0, ${compose.emptyModifier.descriptor}
        :modifier
        check-cast p0, $MODIFIER
        invoke-static { p0, p1 }, ${compose.drawWithContent.descriptor}
        move-result-object v0
        return-object v0
        """,
    )
    stub(
        "drawContent", 0,
        """
        check-cast p0, ${compose.drawScope}
        invoke-virtual { p0 }, ${compose.drawContent.descriptor}
        return-void
        """,
    )
    val androidCanvas = compose.androidCanvasField.definingClass
    stub(
        "nativeCanvas", 2,
        """
        check-cast p0, ${compose.drawScope}
        iget-object v0, p0, ${compose.canvasDrawScopeField.descriptor}
        iget-object v0, v0, ${compose.drawParamsField.descriptor}
        iget-object v0, v0, ${compose.canvasField.descriptor}
        instance-of v1, v0, $androidCanvas
        if-eqz v1, :none
        check-cast v0, $androidCanvas
        iget-object v0, v0, ${compose.androidCanvasField.descriptor}
        return-object v0
        :none
        const/4 v0, 0x0
        return-object v0
        """,
    )
    stub(
        "drawSize", 2,
        """
        check-cast p0, ${compose.drawScope}
        iget-object v0, p0, ${compose.canvasDrawScopeField.descriptor}
        iget-object v0, v0, ${compose.drawParamsField.descriptor}
        iget-wide v0, v0, ${compose.sizeField.descriptor}
        return-wide v0
        """,
    )
    stub(
        "bitmapPainter", 2,
        """
        new-instance v0, ${badges.imageBitmap}
        invoke-direct { v0, p0 }, ${badges.imageBitmap}-><init>(Landroid/graphics/Bitmap;)V
        new-instance v1, ${badges.bitmapPainter.definingClass}
        invoke-direct { v1, v0 }, ${badges.bitmapPainter.descriptor}
        return-object v1
        """,
    )
    val painter = badges.bitmapPainter.definingClass
    stub(
        "image", 11,
        """
        move-object v0, p0
        check-cast v0, $painter
        move-object v1, p1
        move-object v2, p2
        check-cast v2, $MODIFIER
        const/4 v3, 0x0
        const/4 v4, 0x0
        const/4 v5, 0x0
        const/4 v6, 0x0
        move-object v7, p3
        check-cast v7, $COMPOSER
        const/4 v8, 0x0
        const/4 v9, 0x0
        const/16 v10, 0x7be0
        invoke-static/range { v0 .. v10 }, ${badges.image.descriptor}
        return-void
        """,
    )
    val initTypes = compose.intStateInit.types
    val initCall = when {
        initTypes == listOf("I") -> """
            new-instance v0, ${compose.intState}
            invoke-direct { v0, p0 }, ${compose.intStateInit.descriptor}
            return-object v0
        """
        initTypes == listOf("Ljava/lang/Integer;") || initTypes == listOf("Ljava/lang/Object;") -> """
            new-instance v0, ${compose.intState}
            invoke-static { p0 }, Ljava/lang/Integer;->valueOf(I)Ljava/lang/Integer;
            move-result-object v1
            invoke-direct { v0, v1 }, ${compose.intStateInit.descriptor}
            return-object v0
        """
        initTypes.isEmpty() -> """
            new-instance v0, ${compose.intState}
            invoke-direct { v0 }, ${compose.intStateInit.descriptor}
            return-object v0
        """
        else -> {
            val args = initTypes.mapIndexed { idx, t ->
                val reg = "v${idx + 1}"
                when (t) {
                    "I" -> "move $reg, p0"
                    "J" -> "const-wide/16 $reg, 0x0"
                    "F" -> "const/4 $reg, 0x0"
                    "D" -> "const-wide/16 $reg, 0x0"
                    "Z", "B", "S", "C" -> "const/4 $reg, 0x0"
                    "Ljava/lang/Integer;", "Ljava/lang/Object;" ->
    "invoke-static { p0 }, Ljava/lang/Integer;->valueOf(I)Ljava/lang/Integer;\nmove-result-object $reg"
                    else -> "const/4 $reg, 0x0"
                }
            }.joinToString("\n")
            val regList = (0..initTypes.size).joinToString(", ") { "v$it" }
            """
            new-instance v0, ${compose.intState}
            $args
            invoke-direct { $regList }, ${compose.intStateInit.descriptor}
            return-object v0
            """
        }
    }
    stub("intState", initTypes.size + 1, initCall)

    val getBoxed = compose.intStateGet.returnType == "Ljava/lang/Integer;"
    stub(
        "readIntState", 1,
        if (getBoxed) {
            """
            check-cast p0, ${compose.intState}
            invoke-virtual { p0 }, ${compose.intStateGet.descriptor}
            move-result-object v0
            check-cast v0, Ljava/lang/Integer;
            invoke-virtual { v0 }, Ljava/lang/Integer;->intValue()I
            move-result v0
            return v0
            """
        } else {
            """
            check-cast p0, ${compose.intState}
            invoke-virtual { p0 }, ${compose.intStateGet.descriptor}
            move-result v0
            return v0
            """
        },
    )
    val setBoxed = compose.intStateSet.types == listOf("Ljava/lang/Object;")
    stub(
        "writeIntState", 1,
        if (setBoxed) {
            """
            check-cast p0, ${compose.intState}
            invoke-static { p1 }, Ljava/lang/Integer;->valueOf(I)Ljava/lang/Integer;
            move-result-object v0
            invoke-virtual { p0, v0 }, ${compose.intStateSet.descriptor}
            return-void
            """
        } else {
            """
            check-cast p0, ${compose.intState}
            invoke-virtual { p0, p1 }, ${compose.intStateSet.descriptor}
            return-void
            """
        },
    )
    stub(
        "immutableList", 1,
        """
        invoke-static { p0 }, ${badges.toImmutableList.descriptor}
        move-result-object v0
        return-object v0
        """,
    )
    stub(
        "emptyImmutableList", 2,
        """
        new-instance v0, ${badges.emptyList.definingClass}
        const/4 v1, 0x0
        new-array v1, v1, [Ljava/lang/Object;
        invoke-direct { v0, v1 }, ${badges.emptyList.descriptor}
        return-object v0
        """,
    )
    stub(
        "affiliateBadge", 2,
        """
        new-instance v0, ${badges.itemType}
        const/4 v1, 0x0
        invoke-direct { v0, p0, p1, v1 }, ${badges.itemConstructor.descriptor}
        return-object v0
        """,
    )
}

private fun BytecodePatchContext.writeAboutApiSpec() {
    val repository = AboutRepositoryFingerprint.matchAll().first().originalClassDef.type

    val about = AboutMetadataToStringFingerprint.matchAll().firstOrNull { match ->
        val fields = runCatching { toStringFields(match.originalMethod) }.getOrNull()
        fields != null && "basedInCountry" in fields && "usernameChangeData" in fields
    } ?: AboutMetadataToStringFingerprint.matchAll().first()
    val aboutFields = toStringFields(about.originalMethod)
    val basedIn = aboutFields.field("ProfileAboutMetadata", "basedInCountry", STRING)
    val appSource = aboutFields.field("ProfileAboutMetadata", "appSource", STRING)
    val accurate = aboutFields.field("ProfileAboutMetadata", "isLocationAccurate", "Z")
    val affiliate = aboutFields.field("ProfileAboutMetadata", "affiliateData")
    val verifiedSince = aboutFields.field("ProfileAboutMetadata", "verifiedSince")
    val verifiedYear = aboutFields.field("ProfileAboutMetadata", "verifiedSinceOverride", "Ljava/lang/Long;")
    val idVerified = aboutFields.field("ProfileAboutMetadata", "isIdVerified", "Ljava/lang/Boolean;")
    val usernameChanges = aboutFields.field("ProfileAboutMetadata", "usernameChangeData")
    val changeCount = toStringFieldsOf(usernameChanges.type).field("UsernameChangeData", "count", "I")

    val affiliateData = AffiliateDataToStringFingerprint.matchAll().firstOrNull {
        it.originalClassDef.type == affiliate.type
    } ?: AffiliateDataToStringFingerprint.matchAll().first()
    if (affiliateData.originalClassDef.type != affiliate.type) throw PatchException("affiliateData is ${affiliate.type}")
    val username = toStringFields(affiliateData.originalMethod).field("AffiliateData", "username", STRING)

    val minimalUser = MinimalUserToStringFingerprint.matchAll().firstOrNull { match ->
        val fields = runCatching { toStringFields(match.originalMethod) }.getOrNull()
        fields != null && "id" in fields && "createdAt" in fields
    } ?: MinimalUserToStringFingerprint.matchAll().first()
    val minimalFields = toStringFields(minimalUser.originalMethod)
    val id = minimalFields.field("MinimalUser", "id")
    val idValue = instanceField(id.type, "long id field of ${id.type}") { it.type == "J" }
    val createdAt = minimalFields.field("MinimalUser", "createdAt")
    if (verifiedSince.type != createdAt.type) throw PatchException("verifiedSince is ${verifiedSince.type}, not ${createdAt.type}")

    val payload = toStringFields(
        (UserWithAboutToStringFingerprint.matchAll().firstOrNull { match ->
            val fields = runCatching { toStringFields(match.originalMethod) }.getOrNull()
            fields != null && "profileAboutMetadata" in fields
        } ?: UserWithAboutToStringFingerprint.matchAll().first()).originalMethod
    )
    payload.field("UserWithProfileAboutMetadata", "user", minimalUser.originalClassDef.type)
    payload.field("UserWithProfileAboutMetadata", "profileAboutMetadata", about.originalClassDef.type)

    replaceStubWithString(
        HOOKS_CLASS,
        "aboutApiSpec",
        listOf(
            repository.toJavaClassName(),
            about.originalClassDef.type.toJavaClassName(),
            basedIn.name,
            appSource.name,
            accurate.name,
            affiliate.name,
            username.name,
            minimalUser.originalClassDef.type.toJavaClassName(),
            id.name,
            idValue.name,
            verifiedSince.name,
            verifiedYear.name,
            idVerified.name,
            usernameChanges.name,
            changeCount.name,
        ).joinToString("|"),
    )
}

private fun BytecodePatchContext.writeClientEventSpec() {
    val item = "Lcom/x/thrift/clientapp/gen/Item;"
    val details = "Lcom/x/thrift/clientapp/gen/TweetDetails;"
    val itemType = "Lcom/x/thrift/clientapp/gen/ItemType;"
    fun requireField(classType: String, name: String, type: String, static: Boolean = false) {
        classDefBy(classType).fields.firstOrNull { it.name == name && it.type == type && it.isStatic == static }
            ?: throw PatchException("$classType has no field $name:$type")
    }
    requireField(LOG_EVENT, "event_name", STRING)
    requireField(LOG_EVENT, "items", "Ljava/util/List;")
    requireField(item, "tweet_details", details)
    requireField(details, "author_id", "Ljava/lang/Long;")
    requireField(item, "id", "Ljava/lang/Long;")
    requireField(item, "item_type", itemType)
    requireField(itemType, "value", "I")
    requireField(itemType, "TWEET", "I", static = true)
    replaceStubWithString(
        HOOKS_CLASS,
        "clientEventSpec",
        listOf(
            LOG_EVENT.toJavaClassName(), "event_name", "items",
            item.toJavaClassName(), "tweet_details", "author_id", "id", "item_type", "value", "TWEET",
        ).joinToString("|"),
    )
}
