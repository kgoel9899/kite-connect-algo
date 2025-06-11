package com.example.kite_connect_test;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class KiteConnectTestApplication {

	public static void main(String[] args) {
		SpringApplication.run(KiteConnectTestApplication.class, args);
	}
}
