package com.example.receptionist.config;

import com.example.receptionist.domain.hours.BusinessHoursResult;
import com.example.receptionist.domain.hours.BusinessHoursService;
import com.example.receptionist.domain.reservation.InMemoryReservationProvider;
import com.example.receptionist.domain.reservation.ReservationService;
import com.example.receptionist.domain.reservation.ReservationValidator;
import com.example.receptionist.domain.transfer.GlobalActionPolicy;
import com.example.receptionist.domain.transfer.TransferRoutingService;
import com.example.receptionist.domain.transfer.TransferTarget;
import com.example.receptionist.graph.GraphRunner;
import com.example.receptionist.llm.LlmClient;
import com.example.receptionist.llm.OpenaiLlmClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;

public record AppConfig(
        Llm llm,
        String defaultTransferNumber,
        boolean enableCallTransfer,
        String initialGreeting,
        boolean enableLlmNlg
) {
    private static final Map<String, String> DOTENV = loadDotEnv();

    public static AppConfig fromEnv() {
        return new AppConfig(
                Llm.fromEnv(),
                getOrDefault("DEFAULT_TRANSFER_NUMBER", "+10000000000"),
                getBooleanOrDefault("ENABLE_CALL_TRANSFER", false),
                getOrDefault("INITIAL_GREETING", "Hello, thanks for calling. How can I help you today?"),
                getBooleanOrDefault("ENABLE_LLM_NLG", true)
        );
    }

    public record Llm(
            String provider,
            String openaiApiKey,
            String openaiBaseUrl,
            String llmModel,
            String googleApiKey
    ) {
        public static Llm fromEnv() {
            String model = getOrDefault("LLM_MODEL",
                    getOrDefault("GOOGLE_MODEL", "gemini-3.1-flash-lite-preview"));
            return new Llm(
                    getOrDefault("LLM_PROVIDER", "openai_compat"),
                    get("OPENAI_API_KEY"),
                    get("OPENAI_BASE_URL"),
                    model,
                    get("GOOGLE_API_KEY")
            );
        }
    }

    private static String get(String key) {
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) {
            return env;
        }
        return DOTENV.get(key);
    }

    private static String getOrDefault(String key, String defaultValue) {
        String value = get(key);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static boolean getBooleanOrDefault(String key, boolean defaultValue) {
        String value = get(key);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(value);
    }

    private static Map<String, String> loadDotEnv() {
        Path envFile = Path.of(".env");
        if (!Files.exists(envFile)) {
            return Map.of();
        }

        try {
            List<String> lines = Files.readAllLines(envFile, StandardCharsets.UTF_8);
            Map<String, String> vars = new HashMap<>();
            for (String rawLine : lines) {
                if (rawLine == null) {
                    continue;
                }
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int idx = line.indexOf('=');
                if (idx <= 0) {
                    continue;
                }

                String key = line.substring(0, idx).trim();
                String value = line.substring(idx + 1).trim();
                if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length() - 1);
                }
                vars.put(key, value);
            }
            return Map.copyOf(vars);
        } catch (IOException ignored) {
            return Map.of();
        }
    }
}

@Configuration
class RuntimeWiringConfig {

    @Bean
    AppConfig appConfig() {
        return AppConfig.fromEnv();
    }

    @Bean
    GraphRunner graphRunner(AppConfig appConfig) {
        LlmClient llmClient = new OpenaiLlmClient(appConfig.llm());
        BusinessHoursService businessHoursService = new BusinessHoursService(RuntimeWiringConfig::defaultHours);
        ReservationService reservationService = new ReservationService(new InMemoryReservationProvider(), new ReservationValidator());
        GlobalActionPolicy globalActionPolicy = new GlobalActionPolicy(
                new TransferRoutingService(
                        reason -> new TransferTarget("host", appConfig.defaultTransferNumber()),
                        appConfig.defaultTransferNumber()
                )
        );

        return new GraphRunner(
                llmClient,
                businessHoursService,
                reservationService,
                globalActionPolicy,
                appConfig.enableLlmNlg()
        );
    }

    private static BusinessHoursResult defaultHours(LocalDate date, String ignoredLocation) {
        DayOfWeek day = date.getDayOfWeek();
        if (day == DayOfWeek.SUNDAY) {
            return new BusinessHoursResult(false, "", "", "We are closed on Sundays.");
        }
        return new BusinessHoursResult(true, "09:00", "22:00", "We are open from 9 AM to 10 PM.");
    }
}
