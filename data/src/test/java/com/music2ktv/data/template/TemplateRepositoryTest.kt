package com.music2ktv.data.template

import com.music2ktv.data.db.TemplateDao
import com.music2ktv.data.db.TemplateEntity
import com.music2ktv.engine.template.BuiltinTemplates
import com.music2ktv.engine.template.LyricLayout
import com.music2ktv.engine.template.TemplateCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TemplateRepositoryTest {
    private class MemoryTemplateDao(
        initial: List<TemplateEntity> = emptyList(),
    ) : TemplateDao {
        val rows = MutableStateFlow(initial.associateBy { it.id })

        override fun observe(): Flow<List<TemplateEntity>> = rows.map { it.values.sortedBy { row -> row.id } }

        override suspend fun save(entity: TemplateEntity) {
            rows.value = rows.value + (entity.id to entity)
        }

        override suspend fun delete(id: String) {
            rows.value = rows.value - id
        }
    }

    @Test
    fun editingLegacyV1OverrideToSideCoverUpgradesSavedAndExportedJsonToV2() =
        runTest {
            val v1OverrideJson =
                """{"id":"builtin.classic","name":"经典 KTV","version":1,"builtin":true,"lyric":{"layout":"classic_two_line","fontSizeSp":72}}"""
            val dao = MemoryTemplateDao(listOf(TemplateEntity("builtin.classic", v1OverrideJson)))
            val selectedId = MutableStateFlow(BuiltinTemplates.CLASSIC.id)
            val repoScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            try {
                val repo =
                    TemplateRepository(
                        dao = dao,
                        selectedTemplateId = selectedId,
                        selectTemplateId = { selectedId.value = it },
                        scope = repoScope,
                    )

                // 1) 加载旧 v1 覆盖
                val loaded = repo.selected.value
                assertEquals(1, loaded.version)
                assertEquals(LyricLayout.CLASSIC_TWO_LINE, loaded.lyric.layout)

                // 2) 编辑为左侧封面并保存
                val edited = loaded.copy(lyric = loaded.lyric.copy(layout = LyricLayout.SIDE_COVER))
                repo.save(edited)

                // 3) 检查落库与导出的 JSON 均已升级为 v2
                val stored = dao.rows.value.getValue("builtin.classic")
                val decodedStored = TemplateCodec.decode(stored.json)
                assertEquals(2, decodedStored.version)
                assertEquals(LyricLayout.SIDE_COVER, decodedStored.lyric.layout)

                val exportedJson = TemplateCodec.encode(repo.selected.value)
                assertTrue(exportedJson.contains("\"version\": 2"))
                assertTrue(exportedJson.contains("\"side_cover\""))
                assertEquals(2, TemplateCodec.decode(exportedJson).version)
            } finally {
                repoScope.cancel()
            }
        }
}
