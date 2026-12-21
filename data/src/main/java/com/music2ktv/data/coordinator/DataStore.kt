package com.music2ktv.data.coordinator

import android.content.Context
import com.music2ktv.data.db.MusicDatabase
import com.music2ktv.data.library.Library
import com.music2ktv.data.library.RoomSongStore
import com.music2ktv.data.security.CredentialCipher
import com.music2ktv.data.source.SourceRepository
import okhttp3.OkHttpClient

class DataStore(
    private val context: Context,
) {
    private val database = MusicDatabase.create(context)
    val library = Library(database)
    val songStore = RoomSongStore(database)
    val lyrics = database.lyricsDao()

    fun sources(
        cipher: CredentialCipher,
        client: OkHttpClient,
    ): SourceRepository = SourceRepository(database, cipher, context = context, sharedClient = client)
}
