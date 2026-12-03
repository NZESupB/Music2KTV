package com.music2ktv.data.template

import com.music2ktv.data.db.MusicDatabase
import com.music2ktv.data.db.TemplateDao
import com.music2ktv.data.db.TemplateEntity
import com.music2ktv.data.settings.Preferences
import com.music2ktv.engine.template.BuiltinTemplates
import com.music2ktv.engine.template.KtvTemplate
import com.music2ktv.engine.template.TemplateCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.util.UUID

class TemplateRepository internal constructor(
    private val dao: TemplateDao,
    selectedTemplateId: Flow<String>,
    private val selectTemplateId: (String) -> Unit,
    scope: CoroutineScope,
) {
    constructor(
        db: MusicDatabase,
        preferences: Preferences,
        scope: CoroutineScope,
    ) : this(
        dao = db.templateDao(),
        selectedTemplateId = preferences.state.map { it.templateId },
        selectTemplateId = preferences::selectTemplate,
        scope = scope,
    )

    val all =
        dao
            .observe()
            .map { rows ->
                val saved = rows.map { TemplateCodec.decode(it.json) }.associateBy { it.id }
                BuiltinTemplates.ALL.map { saved[it.id]?.copy(builtin = true) ?: it } +
                    saved.values.filter { t -> BuiltinTemplates.ALL.none { it.id == t.id } }.map { it.copy(builtin = false) }
            }.stateIn(scope, SharingStarted.Eagerly, BuiltinTemplates.ALL)

    val selected =
        combine(all, selectedTemplateId) { templates, templateId ->
            templates.firstOrNull { it.id == templateId } ?: BuiltinTemplates.CLASSIC
        }.stateIn(scope, SharingStarted.Eagerly, BuiltinTemplates.CLASSIC)

    suspend fun save(template: KtvTemplate) {
        val normalized = template.withRequiredVersion()
        TemplateCodec.validate(normalized)
        dao.save(TemplateEntity(normalized.id, TemplateCodec.encode(normalized)))
    }

    suspend fun duplicate(template: KtvTemplate): KtvTemplate {
        val copy =
            template
                .copy(id = UUID.randomUUID().toString(), name = template.name.take(65) + " 副本", builtin = false)
                .withRequiredVersion()
        save(copy)
        selectTemplateId(copy.id)
        return copy
    }

    suspend fun reset(id: String) {
        dao.delete(id)
        if (BuiltinTemplates.ALL.none { it.id == id }) selectTemplateId(BuiltinTemplates.CLASSIC.id)
    }

    suspend fun import(text: String): KtvTemplate = duplicate(TemplateCodec.decode(text))
}
