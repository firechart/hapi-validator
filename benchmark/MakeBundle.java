import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/// Puts the JSON resources of a folder into one Bundle, so that the same resources can be sent to
/// the service one by one (`$validate`) and all at once (`$validate-bundle`). Single file, no
/// dependencies:
///
///     java benchmark/MakeBundle.java <dir> <bundle-file>
///
/// The resources are copied as they are, in the order of their file names, which is the order in
/// which benchmark/LoadTest.java sends them. Prints the number of entries.
public class MakeBundle {

    public static void main(String[] args) throws Exception {
        var out = new StringBuilder("{\"resourceType\": \"Bundle\", \"type\": \"collection\", \"entry\": [");
        int entries = 0;
        try (var paths = Files.list(Path.of(args[0]))) {
            for (var p : paths.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                out.append(entries++ == 0 ? "" : ",")
                        .append("\n{\"resource\": ")
                        .append(Files.readString(p, StandardCharsets.UTF_8).strip())
                        .append("}");
            }
        }
        out.append("\n]}\n");
        var target = Path.of(args[1]);
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        Files.writeString(target, out, StandardCharsets.UTF_8);
        System.out.println(entries);
    }
}
