package com.kinetix.payment.api.grpc;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.BindableService;
import io.grpc.ServerServiceDefinition;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.grpc.server.autoconfigure.GrpcServerServicesAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

class GrpcReflectionConfigurationTest {
    private static final String REFLECTION_V1 = "grpc.reflection.v1.ServerReflection";

    @Test
    void applicationYamlEnablesGrpcServerReflectionUnderSpringBoot42() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
            .load("application", new ClassPathResource("application.yml"));

        ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(ctx -> sources.forEach(ctx.getEnvironment().getPropertySources()::addLast))
            .withConfiguration(AutoConfigurations.of(GrpcServerServicesAutoConfiguration.class))
            .withBean("dummyGrpcService", BindableService.class, () -> () -> ServerServiceDefinition.builder("kinetix.probe.Dummy").build());

        runner.run(context -> {
            List<String> services = context.getBeansOfType(BindableService.class).values().stream()
                .map(service -> service.bindService().getServiceDescriptor().getName())
                .toList();

            assertTrue(
                services.contains(REFLECTION_V1),
                "expected " + REFLECTION_V1 + " to be registered by application.yml, got: " + services
            );
        });
    }
}
