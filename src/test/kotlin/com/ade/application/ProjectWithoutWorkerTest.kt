package com.ade.application

import com.ade.FakeInstalledGitHub
import com.ade.FakeProjectConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.Viewer
import com.ade.domain.WorkerDisabledException
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import

@Tag("db")
@Import(MySqlTestConfiguration::class, TestProjects::class, TestLogin::class, FakeProjectConfiguration::class)
@SpringBootTest(properties = ["ade.mode=app"])
class ProjectWithoutWorkerTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val gitHub: FakeInstalledGitHub,
    @param:Autowired private val pauseProject: PauseProject,
    @param:Autowired private val resumeProject: ResumeProject,
    @param:Autowired private val recheckProject: RecheckProject,
    @param:Autowired private val suggestProjectSettings: SuggestProjectSettings,
) {
    @Test
    @DisplayName("worker를 끈 서버도 뜨고 프로젝트를 멈추거나 다시 확인할 수 있다. 저장소를 읽어야 하는 것은 까닭을 알리고 하지 않는다")
    fun startsWithoutWorker() {
        val viewer: Viewer = testProjects.viewer().also { gitHub.install(it) }
        val project: Project = testProjects.create(viewer, ProjectState.READY).also { gitHub.add(it.repository) }

        pauseProject.execute(viewer, project.id, project.version)
        recheckProject.execute(viewer, project.id)

        assertThrows(WorkerDisabledException::class.java) { suggestProjectSettings.execute(viewer, project.id, branch = null) }
        val version: Int = project.version + 1
        assertThrows(WorkerDisabledException::class.java) { resumeProject.execute(viewer, project.id, version) }
    }
}
