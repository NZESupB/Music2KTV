package com.music2ktv.data.vocal

import com.music2ktv.engine.vocal.VocalChunkPlanner
import com.music2ktv.engine.vocal.VocalStemWindow

/** 音频线程读取同一代次的不可变窗口，不访问解码器、磁盘或推理进程。 */
internal interface VocalStemSource {
    val planner: VocalChunkPlanner
    val window: VocalStemWindow
}
