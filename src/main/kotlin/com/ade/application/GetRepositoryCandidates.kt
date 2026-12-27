package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.InstallationReader
import com.ade.domain.RepositoryCandidates
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 그 설치에서 등록할 수 있는 저장소를 한 쪽씩 조회. query는 이름의 일부다.
@Service
@ConditionalOnAppMode
class GetRepositoryCandidates(
    private val installationReader: InstallationReader,
) {
    fun execute(viewer: Viewer, token: UserToken, installationId: Long, query: String?, page: Int): RepositoryCandidates =
        installationReader.readCandidates(viewer, token, installationId, query, page)
}
