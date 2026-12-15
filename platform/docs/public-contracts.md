# T01 公共契约与最小补充

来源：D14 §4.1–4.4、§5.1、§6.2、§7.1–7.3，V0.3 §6.1；2026-11-25 用户明确接受 K3a。这里记录实现所需的普通字段规则，不冻结 SDK，不改变事件/执行/恢复协议。

| 类型 | 必填、空值与作用域 | 校验范围 |
|---|---|---|
| Identity | 不透明本地身份；1–128 位 ASCII 字母数字及 `._:-`，首位字母数字；不自动 trim | T01 有限传输 profile；不是显示名或授权证明；space/holder 等在容器中显式关联 |
| RequestIdentity | spaceId、actorId、action、requestId 必填 | 幂等身份描述，认证与持久冲突判定属 T02 |
| PackageDigest | `sha256:`＋64 位小写十六进制 | 原始字节；不对解压/规范化内容重新定义摘要 |
| Revision | 0 或无前导零的非负十进制，最多128位，字符串传输 | 不借 JavaScript number；比较限定同一绑定范围由消费者负责 |
| PublicValue / ValueType | 封闭值树和显式声明；ObjectType 不允许额外字段；FieldSpec 区分必填与可空 | int64/timestamp 秒字符串，decimal 精确 scale、不舍入；缺失不产生 null |
| Manifest | 格式、包ID/版本/算子类型、definition/configSchema、compatibility、required/provided、backend/frontend 必填 | 描述形状；文件内容、类加载、宿主准入未实现 |
| displayName/description/category/annotations | 可选；文本缺省不伪造；category/annotations 缺省为空；出现时不允许 null | displayName 展示 fallback 由目录消费方处理；annotations 只允许命名空间键和非语义文本 |
| optionalCapabilities | 可省略，缺省空；条目为 capability → OMIT_FEATURE | 最小补充 S；能力被 required 同时声明则拒绝；不能静默改业务结果 |
| InstallReport | reportId、digest、profile、环境、checks 必填；检查有 PASS/FAIL/NOT_APPLICABLE/NOT_VERIFIED | 无“安装完成”派生方法；NOT_VERIFIED 不当 PASS |
| OperationQuery/Snapshot | space/operation 必填；快照含 upload、status、可选 digest/包状态/代次、诊断 | 描述结构；已登记状态必须有代次，有包状态必须有 digest；不实现状态机 |
| PackageReference | ref/space/digest/purpose/holder/generation 必填 | 短期必须有 authorizationExpiresAt，持久不得有；到期不等于释放；用途不等于授权 |
| PreviewContext | 会话、页面实例、临时 nodeId、digest/space、编辑/上下文修订、readOnly/能力必填 | PACKAGE_PREVIEW；persistedGraphRevision=null；未批准/启用页面能力 |
| Diagnostic | code/severity/phase/location/message 必填；causeRef/operationId 可省略 | location 为包路径、JSON Pointer、入口类的可选组合；不回显非法输入正文 |

顶层 DTO 编解码仅允许 InstallContracts 的请求/响应/报告、PackageReference、PreviewContext、Diagnostic；不接受任意 Class 或插件对象。可选 DTO 字段允许缺失，写出时省略；显式 null 不等同缺失并被拒绝。persistedGraphRevision 是唯一明确可空项，必须显式出现为 null。manifest 更严格：出现的可选字段也不能为 null。

解析顺序：边界限额/JSON语法 → 重复字段/尾随输入检查 → 描述字段与类型 → 公共构造不变量；能力准入须另调用 CapabilityNegotiator，输入由相应阶段宿主给出。HTTP 应用尚未暴露这些协议，不能将 DTO 直接绑定到未经鉴权的业务接口。

## 对前稿的最小替代与待办

- D14 §5.1 示例 javaRelease=25：实际 T01 使用已确认17，前稿不改写。
- D14 §4.1 无数值限额：本轮为当前描述/JSON设置有限长度和深度，属可调整 profile，后续不得无声扩大已声明支持范围。
- D14 required/provided/requested 分离不变；新增 optionalCapabilities 显式降级声明，未知必需返回拒绝判定，不将 provided 当 host supported。
- D14 §4.4 的 Planner/Factory 运行相关公共类型尚未全部闭合，清单见 README；未生成替代入口或同名空壳。
- 不提供受控资源引用的任意 URL 解引用；独立公共资源引用值尚未准入，仅保留包用途引用 DTO。
- K2/K5/K3b 继续待决；T01 不能以类型存在作为授权或功能已经上线的证据。
