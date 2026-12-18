package com.rnd.zatca.crypto;

import com.rnd.zatca.config.ZatcaProperties;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

/** Loads every configured device's key and certificate once at startup, never per request. */
@Component
public class CredentialRegistry {
    private final Map<String, DeviceCredentials> byDevice = new TreeMap<>();

    public CredentialRegistry(ZatcaProperties props, ResourceLoader resources) {
        if (props.deviceIds() != null && !props.deviceIds().isEmpty()) {
            String cert = read(resources, props.certificate());
            String key = read(resources, props.privateKey());
            for (String id : props.deviceIds()) {
                if (!id.isBlank()) {
                    byDevice.put(id.trim(), CredentialLoader.load(id.trim(), cert, key));
                }
            }
        }
        if (props.devices() != null) {
            props.devices().forEach((id, d) -> byDevice.put(id,
                    CredentialLoader.load(id, read(resources, d.certificate()), read(resources, d.privateKey()))));
        }
        if (byDevice.isEmpty()) {
            throw new IllegalStateException("no devices configured (zatca.device-ids or zatca.devices)");
        }
    }

    public Optional<DeviceCredentials> find(String deviceId) {
        return Optional.ofNullable(byDevice.get(deviceId));
    }

    public java.util.Set<String> deviceIds() {
        return byDevice.keySet();
    }

    private static String read(ResourceLoader resources, String location) {
        try (InputStream in = resources.getResource(location).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + location, e);
        }
    }
}
