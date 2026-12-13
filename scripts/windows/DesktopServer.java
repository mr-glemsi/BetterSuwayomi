import java.nio.file.*;

class DesktopServer {
    public static void main(String[] args) throws Exception {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData == null || localAppData.isBlank()) {
            throw new IllegalStateException("LOCALAPPDATA environment variable is missing");
        }
        Path data = Path.of(localAppData, "BetterSuwayomi", "Desktop").toAbsolutePath().normalize();
        Files.createDirectories(data);
        if (Files.isSymbolicLink(data)) {
            throw new IllegalStateException("Invalid BetterSuwayomi profile path");
        }
        Path dbFile = data.resolve("database.mv.db");
        if (Files.exists(dbFile) && Files.isSymbolicLink(dbFile)) {
            throw new IllegalStateException("Invalid BetterSuwayomi database link");
        }

        System.setProperty("suwayomi.tachidesk.config.server.rootDir", data.toString());
        System.setProperty("suwayomi.tachidesk.config.server.port", "24567");

        Path stopPath = data.resolve("desktop.stop");
        Files.deleteIfExists(stopPath);
        var stop = stopPath.toFile();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                Files.deleteIfExists(stopPath);
            } catch (Exception ignored) {
            }
        }));
        Thread.ofPlatform().daemon().start(() -> {
            try {
                while (!stop.exists()) {
                    Thread.sleep(400);
                }
                System.exit(0);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        suwayomi.tachidesk.MainKt.main();
    }
}
