package com.music2ktv.data.template

import com.music2ktv.data.db.MusicDatabase
import com.music2ktv.data.db.TemplateEntity
import com.music2ktv.data.settings.Preferences
import com.music2ktv.engine.template.BuiltinTemplates
import com.music2ktv.engine.template.KtvTemplate
import com.music2ktv.engine.template.TemplateCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.util.UUID

class TemplateRepository(
    private val db: MusicDatabase,
    private val preferences: Preferences,
    scope: CoroutineScope,
) {
    val all =
        db
            .templateDao()
            .observe()
            .map { rows ->
                val saved = rows.map { TemplateCodec.decode(it.json) }.associateBy { it.id }
                BuiltinTemplates.ALL.map { saved[it.id]?.copy(builtin = true) ?: it } +
                    saved.values.filter { t -> BuiltinTemplates.ALL.none { it.id == t.id } }.map { it.copy(builtin = false) }
            }.stateIn(scope, SharingStarted.Eagerly, BuiltinTemplates.ALL)

    val selected =
        combine(all, preferences.state) { templates, settings ->
            templates.firstOrNull { it.id == settings.templateId } ?: BuiltinTemplates.CLASSIC
        }.stateIn(scope, SharingStarted.Eagerly, BuiltinTemplates.CLASSIC)

    suspend fun save(template: KtvTemplate) {
        TemplateCodec.validate(template)
        db.templateDao().save(TemplateEntity(template.id, TemplateCodec.encode(template)))
    }

    suspend fun duplicate(template: KtvTemplate): KtvTemplate {
        val copy = template.copy(id = UUID.randomUUID().toString(), name = template.name.take(65) + " 副本", builtin = false)
        save(copy)
        preferences.selectTemplate(copy.id)
        return copy
    }

    suspend fun reset(id: String) {
        db.templateDao().delete(id)
        if (BuiltinTemplates.ALL.none { it.id == id }) preferences.selectTemplate(BuiltinTemplates.CLASSIC.id)
    }

    suspend fun import(text: String): KtvTemplate = duplicate(TemplateCodec.decode(text))
}
