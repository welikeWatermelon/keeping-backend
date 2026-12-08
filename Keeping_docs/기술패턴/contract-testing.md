---
title: Contract Testing (Spring Cloud Contract)
tags: [기술패턴]
created: 2026-12-06
updated: 2026-12-06
---

# Contract Testing (Spring Cloud Contract)

## 1. 왜 계약 테스트인가

MSA에서 서비스가 둘 이상이면 **API 계약이 묵시적 의존성**이 된다. monolith가 응답 필드 이름을 바꾸거나 타입을 바꾸면, 컴파일러가 경고해 주지 않는다. qr-service는 런타임에 `NullPointerException`으로 실패할 뿐이다.

Spring Cloud Contract는 이 계약을 **코드로 못박고 빌드 단계에서 깨진 계약을 감지**한다. 별도 Pact Broker 없이 로컬 Maven 저장소 + Stub JAR로도 완결되는 형태로 셋업되어 있다.

## 2. Producer-Consumer 구도

- **Producer**: monolith — `/internal/*` API를 정의한다.
- **Consumer**: qr-service — `WalletClient`·`CustomerClient` 등 ACL이 monolith를 호출한다.

Producer는 Groovy/YAML DSL로 계약을 작성하고, Consumer는 그 Stub에 대해 WireMock 테스트를 돌린다. 양쪽이 **같은 계약 파일을 공유**하므로 한쪽이 어기면 반드시 빌드가 깨진다.

## 3. 계약 DSL 위치와 예시

```
backend/monolith/src/test/resources/contracts/
  └── internal/
       ├── shouldReturnStoreById.groovy
       └── ...
```

### 예시

```groovy
package contracts.internal

import org.springframework.cloud.contract.spec.Contract

Contract.make {
    description "매장 ID로 매장 정보를 조회한다"

    request {
        method GET()
        url "/internal/stores/1"
        headers {
            header("X-Internal-Auth", "internal-service-token-12345")
        }
    }

    response {
        status OK()
        headers { contentType(applicationJson()) }
        body([
            storeId   : 1,
            storeName : "테스트 매장",
            ownerId   : 100,
            taxIdNumber: "123-45-67890",
            address   : "서울시 강남구",
            active    : true
        ])
    }
}
```

DSL에서 쓰는 키 이름은 **실제 JSON 키**(Jackson 직렬화 결과) 기준으로 작성해야 한다. Java 필드명이 `isActive`라도 기본 Jackson 규칙상 JSON은 `"active"`로 나가므로 계약에는 `active`를 쓴다.

## 4. Stub 생성과 로컬 Maven 배포

`monolith/build.gradle`의 설정:

```gradle
plugins {
    id 'org.springframework.cloud.contract' version '4.1.4'
    id 'maven-publish'
}

contracts {
    contractsDslDir    = file("src/test/resources/contracts")
    baseClassForTests  = "com.ssafy.keeping.contract.BaseContractTest"
    testFramework      = "JUNIT5"
}

publishing {
    publications {
        stubs(MavenPublication) {
            artifact verifierStubsJar
            groupId    = 'com.ssafy'
            artifactId = 'keeping-monolith'
            version    = '0.0.1-SNAPSHOT'
        }
    }
}
```

명령:

```bash
# Producer 측 검증 + Stub JAR 생성 (monolith 디렉토리에서)
(cd monolith && ./gradlew contractTest)

# 로컬 Maven에 Stub 배포
(cd monolith && ./gradlew publishToMavenLocal)
# ~/.m2/repository/com/ssafy/keeping-monolith/0.0.1-SNAPSHOT/ 에 *-stubs.jar
```

`BaseContractTest`는 Producer 쪽 `monolith/src/test/java/.../contract/BaseContractTest.java`에 있으며, Contract 검증용 MockMvc/Context 부트스트랩 역할을 한다.

## 5. Consumer WireMock 자동화

qr-service의 테스트에서는 로컬 Maven에 배포된 Stub JAR을 불러 WireMock 서버로 띄운다.

```gradle
repositories { mavenLocal() }

dependencies {
    testImplementation 'org.springframework.cloud:spring-cloud-contract-wiremock'
}
```

```java
class StoreClientContractTest {
    static WireMockServer wireMock;
    StoreClient storeClient;

    @BeforeAll static void start() {
        wireMock = new WireMockServer(18080);
        wireMock.start();
        WireMock.configureFor("localhost", 18080);
    }

    @BeforeEach void setup() {
        RestTemplate rt = new RestTemplateBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(5))
                .build();
        storeClient = new StoreClient(rt, /* cache repo */, /* cache mode */);
        ReflectionTestUtils.setField(storeClient, "monolithUrl", "http://localhost:18080");
        ReflectionTestUtils.setField(storeClient, "internalAuthToken", "internal-service-token-12345");
    }

    @Test void shouldReturnStoreById() {
        stubFor(get(urlEqualTo("/internal/stores/1"))
            .withHeader("X-Internal-Auth", equalTo("internal-service-token-12345"))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                    {
                      "storeId": 1, "storeName": "테스트 매장", "ownerId": 100,
                      "taxIdNumber": "123-45-67890", "address": "서울시 강남구", "active": true
                    }
                    """)));

        Optional<StoreResponse> result = storeClient.getStore(1L);
        assertThat(result).isPresent();
        assertThat(result.get().getStoreName()).isEqualTo("테스트 매장");
    }
}
```

Consumer 계약 테스트는 `@SpringBootTest`를 일부러 안 쓰고 **필요한 부품만 수동으로 와이어링**한다. 전체 컨텍스트 로딩으로 인한 MySQL 연결 시도, 장비별 환경 민감도를 제거할 수 있다.

## 6. CI 파이프라인 예

```yaml
# Producer 잡 (monolith 독립 Gradle 프로젝트)
- run: (cd monolith && ./gradlew contractTest)
- run: (cd monolith && ./gradlew publishToMavenLocal)
- uses: actions/upload-artifact@v4
  with: { name: stubs, path: ~/.m2/repository/com/ssafy/ }

# Consumer 잡 (needs: producer) — qr-service도 독립 Gradle 프로젝트
- uses: actions/download-artifact@v4
  with: { name: stubs, path: ~/.m2/repository/ }
- run: (cd qr-service && ./gradlew test --tests "*ContractTest")
```

## 7. 자주 걸리는 함정

1. **Boolean 필드명**: Java `isActive` → JSON `active`. 계약에 `isActive`를 쓰면 빗나간다.
2. **`@SpringBootTest` 남용**: ApplicationContext 전체 로딩이 테스트 환경을 까다롭게 만든다. standalone MockMvc(Producer) + 순수 WireMock(Consumer) 조합이 깔끔하다.
3. **Stub 배포 누락**: Producer에서 계약을 바꿨으면 `publishToMavenLocal`을 다시 실행해서 Consumer가 최신 Stub을 집어가게 한다.
4. **Snapshot 버전 겹침**: 여러 브랜치에서 같은 `0.0.1-SNAPSHOT`으로 배포하면 서로 덮어쓴다. 필요하면 브랜치별 버전 suffix.

## 8. 관련 문서

- 실제 계약 디렉토리: `../../monolith/src/test/resources/contracts/`
- Base Class: `../../monolith/src/test/java/com/ssafy/keeping/contract/BaseContractTest.java`
- [[service-communication]] — 계약의 주요 대상 API
- [[acl-pattern]] — ACL 계약을 검증하는 컨트랙트 테스트
