package com.persimmon.pojeureka;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.netflix.eureka.server.EnableEurekaServer;

@SpringBootApplication
@EnableEurekaServer
public class PojEurekaApplication {
	public static void main(String[] args) {
		SpringApplication.run(PojEurekaApplication.class, args);
	}
}
