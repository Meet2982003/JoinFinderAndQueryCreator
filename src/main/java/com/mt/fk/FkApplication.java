package com.mt.fk;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cache.annotation.EnableCaching;

@EnableCaching
@SpringBootApplication
public class FkApplication {

	public static void main(String[] args) {
		SpringApplication.run(FkApplication.class, args);
	}

}
