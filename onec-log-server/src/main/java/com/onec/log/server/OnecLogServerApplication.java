package com.onec.log.server;

import com.onec.log.core.util.UncaughtExceptionLogging;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class OnecLogServerApplication {

	private static final Logger log = LoggerFactory.getLogger(OnecLogServerApplication.class);

	public static void main(String[] args) {
		UncaughtExceptionLogging.installDefaultHandler();
		SpringApplication.run(OnecLogServerApplication.class, args);
		log.info("1C Log Server started successfully");
	}
}
