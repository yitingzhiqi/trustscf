package io.github.yitingzhiqi.trustscf.devicesim;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.iot.api.DeviceSignatures;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeviceStateStoreTest {

    @TempDir
    Path dir;

    @Test
    void keysAndSequenceSurviveARestart() throws Exception {
        var file = dir.resolve("state.properties");
        var first = new DeviceStateStore(file);
        var keys = first.keysFor("DEV-000001");
        assertThat(first.nextSeq("DEV-000001")).isEqualTo(1);
        first.setNextSeq("DEV-000001", 11);
        first.save();

        var second = new DeviceStateStore(file);
        var reloaded = second.keysFor("DEV-000001");

        assertThat(second.nextSeq("DEV-000001")).isEqualTo(11);
        assertThat(reloaded.publicKey().getEncoded()).isEqualTo(keys.publicKey().getEncoded());
        var payload = "x".getBytes(StandardCharsets.UTF_8);
        assertThat(DeviceSignatures.verify(keys.publicKey(), payload,
                DeviceSignatures.sign(reloaded.privateKey(), payload))).isTrue();
    }

    @Test
    void everyDeviceGetsItsOwnKey() throws Exception {
        var store = new DeviceStateStore(dir.resolve("s.properties"));

        assertThat(store.keysFor("DEV-000001").publicKey().getEncoded())
                .isNotEqualTo(store.keysFor("DEV-000002").publicKey().getEncoded());
    }

    @Test
    void fileIsOwnerOnly() throws Exception {
        var file = dir.resolve("s.properties");
        var store = new DeviceStateStore(file);
        store.keysFor("DEV-000001");
        store.save();

        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
        }
        assertThat(Files.list(dir)).containsExactly(file);
    }
}
