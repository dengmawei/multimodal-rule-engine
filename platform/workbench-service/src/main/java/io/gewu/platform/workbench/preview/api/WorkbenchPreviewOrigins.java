package io.gewu.platform.workbench.preview.api;

import java.net.URI;
import java.util.*;

/** Workbench-owned resource URL policy; package service independently enforces resource authority. */
public record WorkbenchPreviewOrigins(String managementOrigin, String pluginOrigin) {
  public WorkbenchPreviewOrigins {
    managementOrigin=origin(managementOrigin); pluginOrigin=origin(pluginOrigin);
    if (managementOrigin.equals(pluginOrigin)) throw new IllegalArgumentException("dedicated plugin origin required");
  }
  private static String origin(String text) {
    var uri=URI.create(text);
    if (!Set.of("http","https").contains(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null
        || uri.getFragment()!=null || uri.getRawQuery()!=null || !uri.getRawPath().isEmpty()
        || uri.getPort()==0 || uri.getPort()>65535) throw new IllegalArgumentException("exact HTTP origin required");
    int port=uri.getPort(); if (port==(uri.getScheme().equals("https") ? 443 : 80)) port=-1;
    return uri.getScheme()+"://"+uri.getHost().toLowerCase(Locale.ROOT)+(port<0 ? "" : ":"+port);
  }
}
