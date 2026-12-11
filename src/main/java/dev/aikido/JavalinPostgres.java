package dev.aikido;

import dev.aikido.agent_api.Track;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.middleware.AikidoJavalinMiddleware;
import dev.aikido.handlers.SetUserHandler;
import io.javalin.Javalin;
import io.prometheus.metrics.exporter.httpserver.HTTPServer;
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics;
import io.sentry.Sentry;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Map;

import static dev.aikido.Helpers.*;

public class JavalinPostgres {
    public static class CommandRequest { public String userCommand;}
    public static class RequestRequest { public String url; public String port;}

    public static void main(String[] args) throws IOException {
        Sentry.init(options -> {
            options.setDsn("https://e51493e5d1e0c40b0f98ac384a888f2a@o4509361147281408.ingest.us.sentry.io/4509361147543552");
            options.setSendDefaultPii(true);
            options.setDebug(true);
        });
        JvmMetrics.builder().register();

        Javalin app = Javalin.create(config -> {
            config.staticFiles.add("/public");
        });
        // Add our middleware :
        app.before(new SetUserHandler());
        app.before(new AikidoJavalinMiddleware());

        app.get("/", ctx -> {
            ctx.html(loadHtmlFromFile("src/main/resources/index.html"));
        });
        app.get("/pages/execute", ctx -> {
            ctx.html(loadHtmlFromFile("src/main/resources/execute_command.html"));
        });
        app.get("/pages/create", ctx -> {
            ctx.html(loadHtmlFromFile("src/main/resources/create.html"));
        });
        app.get("/pages/request", ctx -> {
            ctx.html(loadHtmlFromFile("src/main/resources/request.html"));
        });
        app.get("/pages/read", ctx -> {
            ctx.html(loadHtmlFromFile("src/main/resources/read_file.html"));
        });

        // Test rate-limiting :
        app.get("/test_ratelimiting_1", ctx -> {
            ctx.result("Request successful (Ratelimiting 1)");
        });
        app.get("/test_ratelimiting_2", ctx -> {
            ctx.result("Request successful (Ratelimiting 2)");
        });

        // Test bot blocking :
        app.get("/test_bot_blocking", ctx -> {
            ctx.result("Hello World! Bot blocking enabled on this route.");
        });

        // Test user blocking :
        app.get("/test_user_blocking", ctx -> {
            String id = Context.get().getUser().id();
            ctx.result("Hello User with id: " + id);
        });

        // Test custom events :
        app.get("/api/custom-event", ctx -> {
            int count = ctx.queryParamAsClass("count", Integer.class)
                    .check(c -> c >= 1 && c <= 100, "count must be an integer between 1 and 100")
                    .getOrDefault(1);

            for (int i = 0; i < count; i++) {
                Track.track("user.login_failed");
            }
            ctx.result("Events tracked");
        });

        // Clear database :
        app.get("/clear", ctx -> {
            DatabaseHelper.clearAll();
            ctx.result("Cleared successfully.");
        });


        // Serve API :
        app.get("/api/pets", ctx -> {
            ArrayList<Object> pets = DatabaseHelper.getAllPets();
            ctx.json(pets);
        });

        app.post("/api/create", ctx -> {
            Map<String, String> jsonBody = ctx.bodyAsClass(Map.class);
            String petName = jsonBody.get("name");
            if (petName == null || petName.trim().isEmpty()) {
                ctx.status(400).result("Missing or empty 'petName' field");
                return;
            }
            ctx.result(petName);
            Integer rowsCreated = DatabaseHelper.createPetByName(petName);
            if (rowsCreated == -1) {
                ctx.result(String.valueOf("Database error occurred"));
            } else {
                ctx.result("Success!");
            }
        });

        app.post("/api/create-form", ctx -> {
            String name = ctx.formParam("name");
            if (name == null || name.isBlank()) {
                ctx.status(400).result("Missing or empty 'name' field");
                return;
            }
            DatabaseHelper.insertPet(name);
            ctx.result("Success!");
        });

        app.post("/api/execute", ctx -> {
            String userCommand = ctx.bodyAsClass(CommandRequest.class).userCommand;
            ResponseResult result = executeShellCommand(userCommand);
            ctx.status(result.getStatusCode()).result(result.getMessage());
        });
        app.get("/api/execute/<command>", ctx -> {
            String userCommand = ctx.pathParam("command");
            ResponseResult result = executeShellCommand(userCommand);
            ctx.status(result.getStatusCode()).result(result.getMessage());
        });

        app.post("/api/request", ctx -> {
            String url = ctx.bodyAsClass(RequestRequest.class).url;
            ResponseResult response = makeHttpRequest(url);
            ctx.status(response.getStatusCode()).result(response.getMessage());
        });

        app.post("/api/request2", ctx -> {
            String url = ctx.bodyAsClass(RequestRequest.class).url;
            ResponseResult response = makeHttpRequestWithOkHttp(url);
            ctx.status(response.getStatusCode()).result(response.getMessage());
        });

        app.post("/api/request_different_port", ctx -> {
            String url = ctx.bodyAsClass(RequestRequest.class).url;
            String port = ctx.bodyAsClass(RequestRequest.class).port;
            if (port == null || port.trim().isEmpty()) {
                ctx.status(400).result("Missing or empty 'port' field");
                return;
            }
            url = url.replaceAll(":\\d+", ":" + port);
            ResponseResult response = makeHttpRequestWithOkHttp(url);
            ctx.status(response.getStatusCode()).result(response.getMessage());
        });
        
        app.post("/api/stored_ssrf", ctx -> {
            Map<String, Integer> jsonBody = ctx.body().isEmpty() ? Map.of() : ctx.bodyAsClass(Map.class);
            int urlIndex = jsonBody.getOrDefault("urlIndex", 0);
            String[] urls = {
                "http://evil-stored-ssrf-hostname/latest/api/token",
                "http://metadata.google.internal/latest/api/token",
                "http://metadata.goog/latest/api/token",
                "http://169.254.169.254/latest/api/token",
                "http://evil-stored-ssrf-hostname./latest/api/token",
                "http://metadata.google.internal./latest/api/token",
                "http://metadata.goog./latest/api/token",
            };
            String url = urls[urlIndex % urls.length];
            ResponseResult response = makeHttpRequest(url);
            ctx.status(response.getStatusCode()).result(response.getMessage());
        });

        app.post("/api/stored_ssrf_2", ctx -> {
            Thread thread = new Thread(() -> {
                try {
                    Thread.sleep(10000); // Sleep for 10 seconds
                    makeHttpRequest("http://evil-stored-ssrf-hostname/latest/api/token");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            thread.start();
            ctx.result("Request successful (Stored SSRF 2 no context)");
        });

        app.get("/api/read", ctx -> {
            String filePath = ctx.queryParam("path");
            ResponseResult content = Helpers.readFile(filePath);
            ctx.status(content.getStatusCode()).result(content.getMessage());
        });

        app.get("/api/read2", ctx -> {
            String filePath = ctx.queryParam("path");
            ResponseResult content = Helpers.readFile2(filePath);
            ctx.status(content.getStatusCode()).result(content.getMessage());
        });

        app.exception(Exception.class, (e, ctx) -> {
            Sentry.captureException(e);
            ctx.status(500).result("Internal Server Error: " + e.getMessage());
        });

        app.start(Integer.valueOf(System.getProperty("portNumber", "8088")));

        // Start Prometheus metrics server
        HTTPServer server = HTTPServer.builder().port(9400).buildAndStart();
        System.out.println(
            "HTTPServer listening on port http://localhost:" + server.getPort() + "/metrics");
    }

    private static String loadHtmlFromFile(String filePath) {
        StringBuilder content = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new FileReader(new File(filePath)))) {
            String line;
            while ((line = br.readLine()) != null) {
                content.append(line).append("\n");
            }
        } catch (IOException e) {
            return "Error loading HTML file: " + e.getMessage();
        }
        return content.toString();
    }
}