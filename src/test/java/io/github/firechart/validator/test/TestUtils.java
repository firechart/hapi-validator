package io.github.firechart.validator.test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class TestUtils {
    public static List<File> listResourceFiles() throws IOException {
        Path resourcesPath = Paths.get("src/test/resources");
        try (Stream<Path> paths = Files.walk(resourcesPath)) {
            return paths.filter(Files::isRegularFile).map(Path::toFile).collect(Collectors.toList());
        }
    }

    public static byte[] loadResource(String name) throws IOException {
        return Files.readAllBytes(Paths.get(name));
    }
}
