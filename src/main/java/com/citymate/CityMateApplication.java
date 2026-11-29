package com.citymate;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@MapperScan("com.citymate.mapper")
@SpringBootApplication
public class CityMateApplication {

  public static void main(String[] args) {
    SpringApplication.run(CityMateApplication.class, args);
  }
}
