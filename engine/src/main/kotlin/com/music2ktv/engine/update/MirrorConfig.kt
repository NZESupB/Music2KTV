package com.music2ktv.engine.update

data class MirrorConfig(
    val repositoryOwner: String,
    val repositoryName: String,
    val directNode: MirrorNode,
    val apiPriorityNodes: List<MirrorNode>,
    val webFallbackNodes: List<MirrorNode>,
    val downloadPriorityNodes: List<MirrorNode>,
    val customNodeLabel: String,
) {
    init {
        require(REPOSITORY_SEGMENT.matches(repositoryOwner) && REPOSITORY_SEGMENT.matches(repositoryName)) {
            "仓库坐标无效"
        }
        require(repositoryOwner != "." && repositoryOwner != ".." && repositoryName != "." && repositoryName != "..") {
            "仓库坐标无效"
        }
        require(directNode.isDirect && RequestPurpose.entries.all(directNode::supports)) { "直连节点必须支持全部更新用途" }
        require(customNodeLabel.isNotBlank()) { "自定义镜像名称为空" }
        val nodes = apiPriorityNodes + webFallbackNodes + downloadPriorityNodes
        require(nodes.all { it.id.isNotBlank() && it.label.isNotBlank() }) { "镜像节点标识或名称为空" }
        require(nodes.all { it.prefix == null || MirrorUrlRewriter.normalizeCustomMirrorPrefix(it.prefix) != null }) {
            "镜像节点前缀无效"
        }
        require(nodes.groupBy { it.id }.values.all { group -> group.distinct().size == 1 }) { "镜像节点标识冲突" }
    }

    private companion object {
        val REPOSITORY_SEGMENT = Regex("[A-Za-z0-9_.-]{1,100}")
    }
}
