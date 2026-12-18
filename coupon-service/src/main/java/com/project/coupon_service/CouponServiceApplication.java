package com.project.coupon_service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.project.coupon_service.config.WelcomeCouponProperties;

/**
 * {@code @EnableScheduling} 은 멱등 원장 정리({@code ProcessedEventCleanup}) 때문에 켠다.
 * [JA] {@code @EnableScheduling} は冪等台帳の整理({@code ProcessedEventCleanup})のために有効にする。
 */
@EnableFeignClients
@EnableScheduling
@EnableConfigurationProperties(WelcomeCouponProperties.class)
@SpringBootApplication
public class CouponServiceApplication {

	public static void main(String[] args) {
		SpringApplication.run(CouponServiceApplication.class, args);
	}

}
