package me.startupme.orbits

import com.google.protobuf.ByteString
import io.ktor.http.HttpMethod
import me.startupme.orbits.proto.v1.CreateWorkspace
import me.startupme.orbits.proto.v1.UpdateWorkspace
import me.startupme.orbits.proto.v1.Workspace
import me.startupme.orbits.proto.v1.WorkspaceDirectory
import me.startupme.orbits.proto.v1.Workspaces
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkspaceDirectoryTest {
    @Test
    fun `directory, participation and metadata respect workspace policy`() = orbitsTest(Settings(openSignup = true, openWorkspaceCreation = true)) {
        val admin = signup("admin")
        val owner = signup("owner")
        val visitor = signup("visitor")
        val other = signup("other")
        val base = "/v1/workspaces"
        val directory = "$base/discover"
        val create = CreateWorkspace.newBuilder().setName("Engineering")
        assertEquals(401, rest(HttpMethod.Get, directory).status.value)
        assertEquals(400, rest(HttpMethod.Post, base, owner.token, create.clone().setOpenJoin(true).build()).status.value)
        assertEquals(400, rest(HttpMethod.Post, base, owner.token, create.clone().setDescription("한".repeat(167)).build()).status.value)
        assertEquals(400, rest(HttpMethod.Post, base, owner.token, create.clone().setAvatarJpeg(ByteString.copyFromUtf8("not a jpeg")).build()).status.value)
        val hidden = rest(HttpMethod.Post, base, admin.token, create.clone().setName("Hidden").build()).parse(Workspace.newBuilder())
        val jpeg = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB), "JPEG", it) }
        val listed = rest(HttpMethod.Post, base, owner.token,
            create.setListed(true).setDescription("한국어 Documentation").setAvatarJpeg(ByteString.copyFrom(jpeg.toByteArray())).build())
            .parse(Workspace.newBuilder())
        val url = "$base/${listed.id}"
        assertFalse(hidden.listed)
        assertFalse(listed.openJoin)
        val result = rest(HttpMethod.Get, "$directory?query=documentation", visitor.token).parse(WorkspaceDirectory.newBuilder()).workspacesList.single()
        assertEquals(listed.id, result.id)
        assertEquals(listed.description, result.description)
        assertTrue(!result.avatarJpeg.isEmpty)
        assertEquals(listOf(listed.id), rest(HttpMethod.Get, directory, visitor.token).parse(WorkspaceDirectory.newBuilder()).workspacesList.map { it.id })
        assertEquals(404, rest(HttpMethod.Get, "$url/members", visitor.token).status.value)
        assertEquals(403, rest(HttpMethod.Post, "$url/join", visitor.token).status.value)
        assertEquals(404, rest(HttpMethod.Post, "$base/${hidden.id}/join", visitor.token).status.value)
        val opening = UpdateWorkspace.newBuilder().setOpenJoin(true).build()
        assertEquals(404, rest(HttpMethod.Put, url, visitor.token, opening).status.value)
        rest(HttpMethod.Put, url, owner.token, opening).parse(Workspace.newBuilder())
        repeat(2) {
            val joined = rest(HttpMethod.Post, "$url/join", visitor.token).parse(Workspace.newBuilder())
            assertEquals(Scopes.MEMBER_PRESET.sorted(), joined.scopesList)
        }
        assertEquals(403, rest(HttpMethod.Put, url, visitor.token, UpdateWorkspace.newBuilder().setOpenJoin(false).build()).status.value)
        val closed = rest(HttpMethod.Put, url, owner.token, UpdateWorkspace.newBuilder().setListed(false).setAvatarJpeg(ByteString.EMPTY).build())
            .parse(Workspace.newBuilder())
        assertFalse(closed.openJoin)
        assertTrue(closed.avatarJpeg.isEmpty)
        assertEquals(0, rest(HttpMethod.Get, directory, other.token).parse(WorkspaceDirectory.newBuilder()).workspacesCount)
        assertEquals(404, rest(HttpMethod.Post, "$url/join", other.token).status.value)
        assertEquals(listed.id, rest(HttpMethod.Get, base, visitor.token).parse(Workspaces.newBuilder()).workspacesList.single().id)
    }
}
