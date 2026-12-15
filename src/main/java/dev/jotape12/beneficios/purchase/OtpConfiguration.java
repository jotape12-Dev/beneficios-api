package dev.jotape12.beneficios.purchase;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class OtpConfiguration {
    @Bean
    OtpCodeGenerator otpCodeGenerator(@Value("${app.compra.otp-key}") String otpKey,
            @Value("${app.jwt.secret}") String jwtSecret) {
        return new OtpCodeGenerator(otpKey, jwtSecret);
    }
}
