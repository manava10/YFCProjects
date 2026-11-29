package com.yfctransport.identity;

import jakarta.servlet.http.HttpServletRequest;

final class ClientIpResolver {
  private static final int MAX_IP_LENGTH = 64;

  private ClientIpResolver() {}

  static String resolve(HttpServletRequest request, boolean trustProxy) {
    String ip = null;
    if (trustProxy) {
      String forwarded = request.getHeader("X-Forwarded-For");
      if (forwarded != null && !forwarded.isBlank()) {
        ip = forwarded.split(",")[0].strip();
      }
    }
    if (ip == null || ip.isBlank()) {
      ip = request.getRemoteAddr();
    }
    if (ip == null || ip.isBlank()) {
      return "unknown";
    }
    ip = ip.strip();
    return ip.length() <= MAX_IP_LENGTH ? ip : ip.substring(0, MAX_IP_LENGTH);
  }
}
