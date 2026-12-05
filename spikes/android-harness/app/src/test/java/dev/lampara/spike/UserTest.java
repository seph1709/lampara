package dev.lampara.spike;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Which user a system's terminals start as (/etc/lampara/user, made by user-setup.sh). */
public class UserTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private File system(String conf) throws Exception {
        File root = tmp.newFolder();
        File etc = new File(root, "etc/lampara");
        etc.mkdirs();
        Files.write(new File(root, "etc/passwd").toPath(),
                ("root:x:0:0:root:/root:/bin/bash\nalex:x:1001:1001::/home/alex:/bin/bash\n").getBytes(StandardCharsets.UTF_8));
        if (conf != null) Files.write(new File(etc, "user").toPath(), conf.getBytes(StandardCharsets.UTF_8));
        return root;
    }

    @Test
    public void noUserYetMeansTheSetupRuns() throws Exception {
        assertNull(UbuntuActivity.userOf(system(null)));
    }

    @Test
    public void theUserMadeAtSetupWithTheirIdsAndHome() throws Exception {
        UbuntuActivity.User u = UbuntuActivity.userOf(system("alex\n"));
        assertEquals("alex", u.name);
        assertEquals(1001, u.uid);
        assertEquals(1001, u.gid);
        assertEquals("/home/alex", u.home);
        assertEquals("/bin/bash", u.shell);
    }

    @Test
    public void theUsersGroupsGoWithThem() throws Exception {
        File root = system("alex\n");
        Files.write(new File(root, "etc/group").toPath(),
                ("root:x:0:\nsudo:x:27:alex\ndocker:x:999:bob,alex\nalex:x:1001:\nusers:x:100:bob\n").getBytes(StandardCharsets.UTF_8));
        assertEquals("1001,27,999", UbuntuActivity.userOf(root).groups);
    }

    @Test
    public void rootWhenTheSetupKeptRoot() throws Exception {
        assertSame(UbuntuActivity.User.ROOT, UbuntuActivity.userOf(system("root\n")));
    }

    @Test
    public void aRemovedUserIsAskedForAgain() throws Exception {
        assertNull(UbuntuActivity.userOf(system("gone\n")));
    }
}
