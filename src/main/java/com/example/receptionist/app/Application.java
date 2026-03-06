package com.example.receptionist.app;

import com.example.receptionist.config.AppConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = "com.example.receptionist")
public class Application {

    public static void main(String[] args) {
        SpringApplication.run(Application.class, args);
        AppConfig config = AppConfig.fromEnv();
        System.out.println("Receptionist service bootstrap complete.");
        System.out.println("LLM provider: " + config.llm().provider());
        System.out.println("LLM model: " + config.llm().llmModel());
        System.out.println("WebSocket endpoint: /llm-websocket/{call_id}");
        System.out.println("Call transfer enabled: " + config.enableCallTransfer());
    }
}
