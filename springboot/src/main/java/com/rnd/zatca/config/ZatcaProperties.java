package com.rnd.zatca.config;

import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param zoneId            time zone for the XAdES signing time
 * @param fixedSigningTime  if non-blank, used verbatim as signing time (tests / cross-implementation comparison)
 * @param deviceIds         EGS units that use the default {@code certificate}/{@code privateKey}
 * @param certificate       default CSID certificate (PEM) location
 * @param privateKey        default private key (PEM) location
 * @param devices           per-device certificate/key; each EGS unit has its own ICV/PIH chain
 * @param autoPool          devices used when a request has no deviceId (default: all configured devices)
 */
@ConfigurationProperties("zatca")
public record ZatcaProperties(String zoneId, String fixedSigningTime, List<String> deviceIds, String certificate,
                              String privateKey, Map<String, Device> devices, List<String> autoPool) {

    public record Device(String certificate, String privateKey) {}
}
