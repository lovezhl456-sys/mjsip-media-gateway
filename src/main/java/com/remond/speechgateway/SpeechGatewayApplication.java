package com.remond.speechgateway;

import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.config.RecordingProperties;
import com.remond.speechgateway.config.SessionSetupProperties;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.provider.moss.MossSettings;
import com.remond.speechgateway.provider.openai.LiveSettings;
import com.remond.speechgateway.provider.openai.SpeechSettings;
import com.remond.speechgateway.provider.streaming.StreamingSpeechSettings;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties({GatewayProperties.class, SpeechSettings.class, StreamingSpeechSettings.class,
        MossSettings.class, LiveSettings.class, SessionSetupProperties.class, SipRoutingProperties.class,
        RecordingProperties.class})
public class SpeechGatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(SpeechGatewayApplication.class, args);
    }
}
