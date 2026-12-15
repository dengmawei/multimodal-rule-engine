// Source filtering is a prerequisite only. T07 separately validates bridge messages and revisions.
function origin(value) {
  const parsed = new URL(value);
  if (!['http:', 'https:'].includes(parsed.protocol) || parsed.origin !== value || parsed.username || parsed.password)
    throw new Error('EXACT_PREVIEW_ORIGIN_REQUIRED');
  return parsed;
}

const protectedDocuments=new WeakMap();
/** Applied before the first iframe exists; child CSP cannot prohibit its own navigation. */
export function installHostFramePolicy(document,pluginOrigin) {
  const allowed=origin(pluginOrigin).origin,prior=protectedDocuments.get(document);
  if(prior&&prior!==allowed)throw new Error('PLUGIN_ORIGIN_CHANGE_REQUIRES_RELOAD');
  if(prior)return;
  const policy=document.createElement('meta');
  policy.httpEquiv='Content-Security-Policy';policy.content=`frame-src ${allowed}; object-src 'none'`;
  document.head.append(policy);protectedDocuments.set(document,allowed);
}

export function configurePluginFrame(frame, { managementOrigin, pluginOrigin, resourceUrl }) {
  const management=origin(managementOrigin), plugin=origin(pluginOrigin), resource=new URL(resourceUrl);
  if (management.origin===plugin.origin) throw new Error('DEDICATED_PLUGIN_ORIGIN_REQUIRED');
  // Browser deployment profile also requires host-only management cookies: different ports alone
  // are not a cookie boundary. The API-only two-port integration test is not browser acceptance.
  if (management.hostname===plugin.hostname) throw new Error('MANAGEMENT_COOKIE_HOST_OVERLAP');
  if (resource.origin!==plugin.origin || resource.username || resource.password || resource.search || resource.hash
      || !resource.pathname.startsWith('/plugin/t06/')) throw new Error('BOUND_RESOURCE_URL_REQUIRED');
  frame.setAttribute('sandbox','allow-scripts allow-same-origin');
  frame.setAttribute('allow',"camera 'none'; microphone 'none'; geolocation 'none'; usb 'none'");
  frame.referrerPolicy='no-referrer';
  frame.src=resource.href;
}

export function listenToPluginFrame(host,frame,pluginOrigin,receive) {
  const expected=origin(pluginOrigin).origin;
  let active=true;
  const listener=event=>{
    if (active && event.origin===expected && event.source===frame.contentWindow) receive(event);
  };
  host.addEventListener('message',listener);
  return ()=>{ if(active) { active=false; host.removeEventListener('message',listener); } };
}
