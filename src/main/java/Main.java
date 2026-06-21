import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.*;

public class Main {

    static class BackgroundJob {
        int id;
        long pid;
        String command;
        Process process;

        BackgroundJob(int id, long pid, String command, Process process) {
            this.id = id;
            this.pid = pid;
            this.command = command;
            this.process = process;
        }
    }

    static List<BackgroundJob> jobs = new ArrayList<>();

    static File currentDirectory = new File(System.getProperty("user.dir"));

    static int nextJobId() {
        int maxId = 0;
        for (BackgroundJob job : jobs) {
            if (job.id > maxId) {
                maxId = job.id;
            }
        }
        return maxId + 1;
    }

    static boolean isBuiltin(String command) {
        return command.equals("echo")
                || command.equals("exit")
                || command.equals("type")
                || command.equals("pwd")
                || command.equals("cd")
                || command.equals("jobs");
    }

    static void reapBackgroundJobs(boolean showAll, java.io.PrintStream out) {
        List<BackgroundJob> currentJobs = new ArrayList<>(jobs);
        if (currentJobs.isEmpty()) {
            return;
        }

        String[] statuses = new String[currentJobs.size()];
        char[] markers = new char[currentJobs.size()];

        for (int i = 0; i < currentJobs.size(); i++) {
            BackgroundJob job = currentJobs.get(i);
            boolean alive = job.process.isAlive();
            statuses[i] = alive ? "Running" : "Done";

            char marker = ' ';
            if (i == currentJobs.size() - 1) {
                marker = '+';
            } else if (i == currentJobs.size() - 2) {
                marker = '-';
            }
            markers[i] = marker;
        }

        for (int i = 0; i < currentJobs.size(); i++) {
            BackgroundJob job = currentJobs.get(i);
            String status = statuses[i];
            char marker = markers[i];

            if (showAll || status.equals("Done")) {
                if (status.equals("Running")) {
                    out.printf("[%d]%c  %-24s%s &\n", job.id, marker, status, job.command);
                } else {
                    out.printf("[%d]%c  %-24s%s\n", job.id, marker, status, job.command);
                }
            }
        }

        jobs.removeIf(job -> !job.process.isAlive());
    }

    static void reapBackgroundJobs(boolean showAll) {
        reapBackgroundJobs(showAll, System.out);
    }

    static boolean executeBuiltin(List<String> cmdArgs, java.io.PrintStream out) throws IOException {
        if (cmdArgs.isEmpty()) {
            return false;
        }

        String command = cmdArgs.get(0);

        if (command.equals("exit")) {
            return cmdArgs.size() == 1 || cmdArgs.get(1).equals("0");
        }

        if (command.equals("echo")) {
            for (int i = 1; i < cmdArgs.size(); i++) {
                if (i > 1) out.print(" ");
                out.print(cmdArgs.get(i));
            }
            out.println();
            return false;
        }

        if (command.equals("pwd")) {
            out.println(currentDirectory.getCanonicalPath());
            return false;
        }

        if (command.equals("cd")) {
            if (cmdArgs.size() > 1) {
                String original = cmdArgs.get(1);
                String path = original;

                if (path.equals("~")) {
                    path = System.getenv("HOME");
                } else if (path.startsWith("~/")) {
                    path = System.getenv("HOME") + path.substring(1);
                }

                File newDir;
                if (path.startsWith("/")) {
                    newDir = new File(path);
                } else {
                    newDir = new File(currentDirectory, path);
                }

                try {
                    newDir = newDir.getCanonicalFile();
                    if (newDir.exists() && newDir.isDirectory()) {
                        currentDirectory = newDir;
                    } else {
                        out.println("cd: " + original + ": No such file or directory");
                    }
                } catch (Exception e) {
                    out.println("cd: " + original + ": No such file or directory");
                }
            }
            return false;
        }

        if (command.equals("type")) {
            if (cmdArgs.size() > 1) {
                String arg = cmdArgs.get(1);
                if (isBuiltin(arg)) {
                    out.println(arg + " is a shell builtin");
                } else {
                    File exe = findExecutable(arg);
                    if (exe != null) {
                        out.println(arg + " is " + exe.getAbsolutePath());
                    } else {
                        out.println(arg + ": not found");
                    }
                }
            }
            return false;
        }

        if (command.equals("jobs")) {
            reapBackgroundJobs(true, out);
            return false;
        }

        return false;
    }

    static Thread startCopyThread(InputStream input, OutputStream output) {
        Thread thread = new Thread(() -> {
            try (InputStream in = input; OutputStream out = output) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
            } catch (IOException ignored) {
            }
        });
        thread.start();
        return thread;
    }

    static Thread startDiscardThread(InputStream input) {
        Thread thread = new Thread(() -> {
            try (InputStream in = input) {
                byte[] buffer = new byte[8192];
                while (in.read(buffer) != -1) {
                    // discard
                }
            } catch (IOException ignored) {
            }
        });
        thread.start();
        return thread;
    }

    static void runPipeline(List<List<String>> stages) throws IOException, InterruptedException {
        if (stages == null || stages.size() < 2) {
            return;
        }

        for (List<String> stage : stages) {
            if (stage.isEmpty()) {
                return;
            }
            if (!isBuiltin(stage.get(0)) && findExecutable(stage.get(0)) == null) {
                System.out.println(stage.get(0) + ": command not found");
                return;
            }
        }

        int pipelineLength = stages.size();
        PipedInputStream[] inputs = new PipedInputStream[pipelineLength - 1];
        PipedOutputStream[] outputs = new PipedOutputStream[pipelineLength - 1];
        for (int i = 0; i < pipelineLength - 1; i++) {
            outputs[i] = new PipedOutputStream();
            inputs[i] = new PipedInputStream(outputs[i]);
        }

        List<Thread> threads = new ArrayList<>();
        List<Process> processes = new ArrayList<>();

        for (int i = 0; i < pipelineLength; i++) {
            List<String> stageArgs = stages.get(i);
            boolean first = i == 0;
            boolean last = i == pipelineLength - 1;

            if (isBuiltin(stageArgs.get(0))) {
                if (!first) {
                    threads.add(startDiscardThread(inputs[i - 1]));
                }

                if (last) {
                    if (executeBuiltin(stageArgs, System.out)) {
                        return;
                    }
                } else {
                    java.io.PrintStream pipedOut = new java.io.PrintStream(outputs[i], true);
                    try {
                        if (executeBuiltin(stageArgs, pipedOut)) {
                            return;
                        }
                    } finally {
                        pipedOut.close();
                    }
                }
                continue;
            }

            ProcessBuilder builder = new ProcessBuilder(stageArgs);
            builder.directory(currentDirectory);
            builder.redirectError(ProcessBuilder.Redirect.INHERIT);
            builder.redirectInput(first ? ProcessBuilder.Redirect.INHERIT : ProcessBuilder.Redirect.PIPE);
            builder.redirectOutput(last ? ProcessBuilder.Redirect.INHERIT : ProcessBuilder.Redirect.PIPE);

            Process process = builder.start();
            processes.add(process);

            if (!first) {
                threads.add(startCopyThread(inputs[i - 1], process.getOutputStream()));
            }

            if (!last) {
                threads.add(startCopyThread(process.getInputStream(), outputs[i]));
            }
        }

        for (Process process : processes) {
            process.waitFor();
        }

        for (Thread thread : threads) {
            thread.join();
        }
    }

    public static void main(String[] args) throws IOException {

        try (Scanner scanner = new Scanner(System.in)) {

            while (true) {
                System.out.print("$ ");

                if (!scanner.hasNextLine()) break;

                String input = scanner.nextLine().trim();
                if (input.isEmpty()) continue;

                List<String> tokens = tokenize(input);
                if (tokens.isEmpty()) continue;

                // Parse background operator '&'
                boolean isBackground = false;
                if (!tokens.isEmpty() && tokens.get(tokens.size() - 1).equals("&")) {
                    isBackground = true;
                    tokens.remove(tokens.size() - 1);
                }

                List<List<String>> pipelineStages = new ArrayList<>();
                List<String> currentStage = new ArrayList<>();
                boolean hasPipeline = false;
                for (String token : tokens) {
                    if (token.equals("|")) {
                        hasPipeline = true;
                        pipelineStages.add(currentStage);
                        currentStage = new ArrayList<>();
                    } else {
                        currentStage.add(token);
                    }
                }
                if (hasPipeline) {
                    pipelineStages.add(currentStage);

                    try {
                        runPipeline(pipelineStages);
                    } catch (Exception e) {
                        System.out.println("pipeline: command failed");
                    }

                    reapBackgroundJobs(false);
                    continue;
                }

                // Parse redirection
                String redirectOutPath = null;
                boolean appendOut = false;
                String redirectErrPath = null;
                boolean appendErr = false;

                List<String> cmdArgs = new ArrayList<>();

                for (int i = 0; i < tokens.size(); i++) {
                    String token = tokens.get(i);
                    if (token.equals(">") || token.equals("1>")) {
                        if (i + 1 < tokens.size()) {
                            redirectOutPath = tokens.get(i + 1);
                            i++;
                        }
                    } else if (token.equals(">>") || token.equals("1>>")) {
                        if (i + 1 < tokens.size()) {
                            redirectOutPath = tokens.get(i + 1);
                            appendOut = true;
                            i++;
                        }
                    } else if (token.equals("2>")) {
                        if (i + 1 < tokens.size()) {
                            redirectErrPath = tokens.get(i + 1);
                            i++;
                        }
                    } else if (token.equals("2>>")) {
                        if (i + 1 < tokens.size()) {
                            redirectErrPath = tokens.get(i + 1);
                            appendErr = true;
                            i++;
                        }
                    } else {
                        cmdArgs.add(token);
                    }
                }

                if (cmdArgs.isEmpty()) continue;
                String command = cmdArgs.get(0);

                // Set up redirection for builtins
                java.io.PrintStream originalOut = System.out;
                java.io.PrintStream originalErr = System.err;
                java.io.PrintStream outRedirectStream = null;
                java.io.PrintStream errRedirectStream = null;

                try {
                    if (redirectOutPath != null) {
                        File file = new File(redirectOutPath);
                        if (!file.isAbsolute()) {
                            file = new File(currentDirectory, redirectOutPath);
                        }
                        if (file.getParentFile() != null) {
                            file.getParentFile().mkdirs();
                        }
                        outRedirectStream =
                                new java.io.PrintStream(
                                        new java.io.FileOutputStream(file, appendOut));
                        System.setOut(outRedirectStream);
                    }

                    if (redirectErrPath != null) {
                        File file = new File(redirectErrPath);
                        if (!file.isAbsolute()) {
                            file = new File(currentDirectory, redirectErrPath);
                        }
                        if (file.getParentFile() != null) {
                            file.getParentFile().mkdirs();
                        }
                        errRedirectStream =
                                new java.io.PrintStream(
                                        new java.io.FileOutputStream(file, appendErr));
                        System.setErr(errRedirectStream);
                    }

                    // ---------------- BUILTINS / EXTERNAL COMMANDS ----------------
                    if (isBuiltin(command)) {
                        if (executeBuiltin(cmdArgs, System.out)) {
                            break;
                        }
                    } else {
                        File exe = findExecutable(command);
                        if (exe != null) {
                            try {
                                ProcessBuilder pb = new ProcessBuilder(cmdArgs);
                                pb.directory(currentDirectory);

                                if (redirectOutPath != null) {
                                    File file = new File(redirectOutPath);
                                    if (!file.isAbsolute()) {
                                        file = new File(currentDirectory, redirectOutPath);
                                    }
                                    if (file.getParentFile() != null) {
                                        file.getParentFile().mkdirs();
                                    }
                                    pb.redirectOutput(
                                            appendOut
                                                    ? ProcessBuilder.Redirect.appendTo(file)
                                                    : ProcessBuilder.Redirect.to(file));
                                } else {
                                    pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
                                }

                                if (redirectErrPath != null) {
                                    File file = new File(redirectErrPath);
                                    if (!file.isAbsolute()) {
                                        file = new File(currentDirectory, redirectErrPath);
                                    }
                                    if (file.getParentFile() != null) {
                                        file.getParentFile().mkdirs();
                                    }
                                    pb.redirectError(
                                            appendErr
                                                    ? ProcessBuilder.Redirect.appendTo(file)
                                                    : ProcessBuilder.Redirect.to(file));
                                } else {
                                    pb.redirectError(ProcessBuilder.Redirect.INHERIT);
                                }

                                pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
                                Process p = pb.start();

                                if (isBackground) {
                                    long pid = p.pid();
                                    int jobId = nextJobId();
                                    String jobCmd = String.join(" ", cmdArgs);
                                    jobs.add(new BackgroundJob(jobId, pid, jobCmd, p));
                                    System.out.println("[" + jobId + "] " + pid);
                                } else {
                                    p.waitFor();
                                }
                            } catch (Exception e) {
                                System.out.println(command + ": command failed");
                            }
                        } else {
                            System.out.println(command + ": command not found");
                        }
                    }

                } catch (IOException e) {
                    originalErr.println("shell: failed to redirect: " + e.getMessage());
                } finally {
                    if (outRedirectStream != null) {
                        outRedirectStream.close();
                    }
                    if (errRedirectStream != null) {
                        errRedirectStream.close();
                    }
                    System.setOut(originalOut);
                    System.setErr(originalErr);
                }

                reapBackgroundJobs(false);
            }
        }
    }

    // ---------------- TOKENIZER (quotes) ----------------
    static List<String> tokenize(String input) {

        List<String> tokens = new ArrayList<>();
        StringBuilder cur = new StringBuilder();

        boolean inSingle = false;
        boolean inDouble = false;
        boolean escape = false;

        for (int i = 0; i < input.length(); i++) {

            char c = input.charAt(i);

            if (!inSingle && c == '\\' && !escape) {
                escape = true;
                continue;
            }

            if (escape) {
                cur.append(c);
                escape = false;
                continue;
            }

            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                continue;
            }

            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                continue;
            }

            if (c == ' ' && !inSingle && !inDouble) {
                if (cur.length() > 0) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                }
                continue;
            }

            cur.append(c);
        }

        if (cur.length() > 0) {
            tokens.add(cur.toString());
        }

        return tokens;
    }

    // ---------------- FIND EXECUTABLE ----------------
    static File findExecutable(String command) {
        if (command.contains("/") || command.contains(File.separator)) {
            File file = new File(command);
            if (!file.isAbsolute()) {
                file = new File(currentDirectory, command);
            }
            if (file.exists() && file.isFile() && file.canExecute()) {
                return file;
            }
            return null;
        }

        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return null;

        for (String dir : pathEnv.split(File.pathSeparator)) {

            File file = new File(dir, command);

            if (file.exists() && file.isFile() && file.canExecute()) {
                return file;
            }
        }

        return null;
    }
}