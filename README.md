# luava
龙存通用工具库

## 版本说明

- [变更日志](CHANGELOG.md)
- [0.22.1 发布说明](docs/release-notes/0.22.1.md)（待发布）

## 问题跟踪

- [Cache4Time 手动失效修复方案](docs/cache4time-expiration-fix.md)

## Maven Central 发布

使用 JDK 8 构建。在已由 Git 忽略的 `signing.properties` 中配置 `signing.keyId`、`signing.password` 和 `signing.secretKeyRingFile`。远端发布使用 Central Portal 生成的用户令牌，通过本地属性 `ossrhUsername` 和 `ossrhPassword` 提供。

```powershell
.\gradlew.bat check publishToMavenLocal
.\gradlew.bat publishMavenPublicationToCentralRepository
```

第一条命令在本机验证。第二条命令逐件上传主 JAR、源码 JAR、Javadoc JAR、POM 及其签名和校验文件。正式版本上传后，从同一出口 IP 按 Sonatype 指南调用 `POST /manual/upload/defaultRepository/<namespace>`，用 Portal 中显示的命名空间将部署转入 Central Portal，再手动发布。[Sonatype Gradle 接入说明](https://central.sonatype.org/publish/publish-portal-ossrh-staging-api/#getting-started-for-maven-api-like-plugins)
