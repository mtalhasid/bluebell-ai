package com.bluebell;

import com.bluebell.client.GroqClient;
import com.bluebell.client.UpstashVectorClient;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.web.service.registry.ImportHttpServices;

@SpringBootApplication
@EnableCaching
@EnableAsync
@ConfigurationPropertiesScan
@ImportHttpServices(group = "upstash-vector", types = UpstashVectorClient.class)
@ImportHttpServices(group = "groq", types = GroqClient.class)
public class BluebellApplication {

	public static void main(String[] args) {
		SpringApplication.run(BluebellApplication.class, args);
	}

}
