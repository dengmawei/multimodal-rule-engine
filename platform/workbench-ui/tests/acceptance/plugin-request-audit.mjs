/** Playwright headers() 会省略 cookie 等字段；验收必须使用完整请求头且确实捕获过插件请求。 */
export async function verifyPluginRequests(requests){
  if(!requests.length)throw new Error('NO_PLUGIN_REQUESTS');
  for(const request of requests){
    const headers=await request.allHeaders();
    if(Object.keys(headers).some(key=>['authorization','cookie'].includes(key.toLowerCase())))throw new Error('PLUGIN_CREDENTIAL_PRESENT');
  }
  return requests.length;
}
