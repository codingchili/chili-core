package com.codingchili.core.files;

import io.vertx.core.json.JsonObject;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A directory laid over conf/ (override.dir): its files take the place of the files of the same path, as a whole.
 */
public class ConfigurationOverrideTest {
    private static final String ENGINE = "conf/override-test/engine.yaml";
    private static final String GAME = "conf/override-test/game.yaml";
    private Path directory;

    @Before
    public void setUp() throws Exception {
        directory = Files.createTempDirectory("chili-conf");
        Files.createDirectories(directory.resolve("override-test"));
        Files.writeString(directory.resolve("override-test/game.yaml"), "name: game\n");
        Files.writeString(directory.resolve("override-test/engine.yaml"), "name: override\n");
        System.setProperty(ConfigurationFactory.OVERRIDE_PROPERTY, directory.toString());
    }

    @After
    public void tearDown() {
        System.clearProperty(ConfigurationFactory.OVERRIDE_PROPERTY);
        new File(ENGINE).delete();
        new File(GAME).delete();
        new File("conf/override-test").delete();
        directory.resolve("override-test/game.yaml").toFile().delete();
        directory.resolve("override-test/engine.yaml").toFile().delete();
        directory.resolve("override-test").toFile().delete();
        directory.toFile().delete();
    }

    @Test
    public void fileOfTheOverrideDirectoryTakesThePlace() {
        Assert.assertTrue(ConfigurationFactory.exists(GAME));
        Assert.assertEquals("game", ConfigurationFactory.readObject(GAME).getString("name"));
    }

    @Test
    public void overrideReplacesTheWholeFile() throws Exception {
        new File("conf/override-test").mkdirs();
        Files.writeString(Path.of(ENGINE), "name: engine\nother: kept\n");
        var json = ConfigurationFactory.readObject(ENGINE);

        Assert.assertEquals("override", json.getString("name"));
        Assert.assertFalse(json.containsKey("other"));
    }

    @Test
    public void fileMissingInTheOverrideIsReadFromConf() throws Exception {
        new File("conf/override-test").mkdirs();
        Files.writeString(Path.of("conf/override-test/other.yaml"), "name: engine\n");
        try {
            Assert.assertEquals("conf/override-test/other.yaml", ConfigurationFactory.resolve("conf/override-test/other.yaml"));
            Assert.assertEquals("engine", ConfigurationFactory.readObject("conf/override-test/other.yaml").getString("name"));
        } finally {
            new File("conf/override-test/other.yaml").delete();
        }
    }

    @Test
    public void writesGoToTheOverrideDirectory() {
        ConfigurationFactory.writeObject(new JsonObject().put("name", "written"), "conf/override-test/new.yaml");

        Assert.assertTrue(directory.resolve("override-test/new.yaml").toFile().delete());
        Assert.assertFalse(new File("conf/override-test/new.yaml").exists());
    }

    @Test
    public void withoutTheDirectoryNothingChanges() {
        System.clearProperty(ConfigurationFactory.OVERRIDE_PROPERTY);

        Assert.assertEquals(GAME, ConfigurationFactory.resolve(GAME));
        Assert.assertEquals(GAME, ConfigurationFactory.resolveWrite(GAME));
        Assert.assertFalse(ConfigurationFactory.exists(GAME));
    }

    @Test
    public void onlyPathsUnderConfAreResolved() {
        Assert.assertEquals("other/override-test/game.yaml", ConfigurationFactory.resolve("other/override-test/game.yaml"));
    }
}
