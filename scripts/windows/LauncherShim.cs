using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Windows.Forms;

static class LauncherShim {
    [STAThread]
    static int Main(string[] args) {
        string appDir = Application.StartupPath;
        string jarPath = Path.Combine(appDir, "BetterSuwayomi-Launcher.jar");
        if (!File.Exists(jarPath)) {
            bool tr = CultureInfo.CurrentUICulture.TwoLetterISOLanguageName.Equals("tr", StringComparison.OrdinalIgnoreCase);
            MessageBox.Show(
                tr ? "BetterSuwayomi-Launcher.jar bulunamadı." : "BetterSuwayomi-Launcher.jar was not found.",
                "BetterSuwayomi",
                MessageBoxButtons.OK,
                MessageBoxIcon.Error
            );
            return 1;
        }

        string javaExe = ResolveJavaExecutable(appDir);
        if (javaExe == null) {
            bool tr = CultureInfo.CurrentUICulture.TwoLetterISOLanguageName.Equals("tr", StringComparison.OrdinalIgnoreCase);
            MessageBox.Show(
                tr ? "Java 21 veya üzeri (javaw.exe) bulunamadı. Java kurun veya JAVA_HOME ayarlayın."
                   : "Java 21 or newer (javaw.exe) was not found. Install Java or set JAVA_HOME.",
                "BetterSuwayomi",
                MessageBoxButtons.OK,
                MessageBoxIcon.Error
            );
            return 1;
        }

        string extra = args.Length > 0
            ? " " + string.Join(" ", args.Select(QuoteArg))
            : string.Empty;

        var psi = new ProcessStartInfo(
            javaExe,
            "--add-exports=java.desktop/sun.awt=ALL-UNNAMED -jar " + QuoteArg(jarPath) + extra
        ) {
            WorkingDirectory = appDir,
            UseShellExecute = false,
            CreateNoWindow = true,
        };
        Process.Start(psi);
        return 0;
    }

    static string ResolveJavaExecutable(string appDir) {
        var candidates = new List<string> {
            Path.Combine(appDir, "jre", "bin", "javaw.exe"),
            @"C:\Program Files\Zulu\zulu-25\bin\javaw.exe",
        };
        string javaHome = Environment.GetEnvironmentVariable("JAVA_HOME");
        if (!string.IsNullOrWhiteSpace(javaHome)) {
            candidates.Add(Path.Combine(javaHome.Trim(), "bin", "javaw.exe"));
        }
        string pathEnv = Environment.GetEnvironmentVariable("PATH") ?? string.Empty;
        foreach (string entry in pathEnv.Split(Path.PathSeparator)) {
            string trimmed = entry.Trim().Trim('"');
            if (trimmed.Length > 0) {
                candidates.Add(Path.Combine(trimmed, "javaw.exe"));
            }
        }
        return candidates.FirstOrDefault(File.Exists);
    }

    static string QuoteArg(string arg) {
        if (string.IsNullOrEmpty(arg)) return "\"\"";
        return "\"" + arg.Replace("\"", "\\\"") + "\"";
    }
}
