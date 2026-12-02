package com.rentflow;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.rentflow.config.SecuredKafkaConfigurationValidator;
import com.rentflow.dto.InventoryItemDTO;
import com.rentflow.support.PostgresIntegrationTest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc(print = org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint.NONE)
@org.springframework.test.context.ActiveProfiles({"test", "local"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OpenApiIT extends PostgresIntegrationTest {
    @MockitoBean
    private SecuredKafkaConfigurationValidator kafkaConfiguration;

    private static final Set<String> INVENTORY_FIELDS = Set.of("serialNumber", "type", "name", "status");
    private static final Set<String> INVENTORY_STATUSES =
            Set.of("AVAILABLE", "RESERVED", "RENTED", "INSPECTION_REQUIRED", "UNDER_MAINTENANCE", "RETIRED");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    private JsonNode document;

    @Test
    void exposesPkceConfigurationWithoutSecretsOrPersistentAuthorization() throws Exception {
        mockMvc.perform(get("/v3/api-docs/swagger-config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.persistAuthorization").value(false));
        String initializer = mockMvc.perform(get("/swagger-ui/swagger-initializer.js"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(initializer)
                .contains("inventory-swagger", "usePkceWithAuthorizationCodeGrant", "openid")
                .doesNotContain("clientSecret");
        assertThat(document.at("/components/securitySchemes/inventoryOidc/flows/authorizationCode/authorizationUrl")
                        .asString())
                .isEqualTo(com.rentflow.support.SignedJwtFixture.SHARED.issuer() + "/protocol/openid-connect/auth");
    }

    @BeforeEach
    void loadOpenApiDocument() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andReturn()
                .getResponse();
        document = objectMapper.readTree(response.getContentAsByteArray());
    }

    @Test
    void exposesOnlyTheSevenSecuredInventoryOperations() {
        assertThat(document.path("openapi").asString()).startsWith("3.");
        assertThat(document.at("/info/title").asString()).isEqualTo("RentFlow Inventory API");
        assertThat(document.at("/info/version").asString()).isEqualTo("v1");
        assertThat(document.path("tags").get(0).path("name").asString()).isEqualTo("Inventory");

        JsonNode paths = document.path("paths");
        assertThat(names(paths))
                .containsExactlyInAnyOrder(
                        "/api/v1/inventory",
                        "/api/v1/inventory-history",
                        "/api/v1/inventory/{serialNumber}",
                        "/api/v1/inventory/status");
        assertThat(operation("/api/v1/inventory", "post").path("operationId").asString())
                .isEqualTo("createInventoryItem");
        assertThat(operation("/api/v1/inventory", "get").path("operationId").asString())
                .isEqualTo("listInventoryItems");
        assertThat(operation("/api/v1/inventory/{serialNumber}", "get")
                        .path("operationId")
                        .asString())
                .isEqualTo("getInventoryItem");
        assertThat(operation("/api/v1/inventory/{serialNumber}", "put")
                        .path("operationId")
                        .asString())
                .isEqualTo("replaceInventoryItem");
        assertThat(operation("/api/v1/inventory/{serialNumber}", "delete")
                        .path("operationId")
                        .asString())
                .isEqualTo("deleteInventoryItem");
        assertThat(operation("/api/v1/inventory/status", "patch")
                        .path("operationId")
                        .asString())
                .isEqualTo("transitionInventoryStatus");
        assertThat(operation("/api/v1/inventory-history", "get")
                        .path("operationId")
                        .asString())
                .isEqualTo("listInventoryStatusHistory");
        assertThat(paths.path("/api/v1/inventory").has("patch")).isFalse();
        assertThat(paths.path("/api/v1/inventory/{serialNumber}").has("patch")).isFalse();
        assertThat(names(paths.path("/api/v1/inventory/status"))).containsExactly("patch");
        assertThat(names(paths))
                .noneMatch(path -> path.startsWith("/actuator") || path.equals("/livez") || path.equals("/readyz"));

        assertThat(names(document.at("/components/securitySchemes")))
                .containsExactlyInAnyOrder("bearerJwt", "inventoryOidc");
        for (JsonNode operation : operations()) {
            assertThat(operation.path("security").size()).isEqualTo(2);
            assertThat(operation.path("security").get(1).path("inventoryOidc").isEmpty())
                    .isTrue();
            assertThat(operation.path("description").asString()).contains("Required permission:");
        }
    }

    @Test
    void documentsEachOperationsPermissionsCallersAndReplayScope() {
        assertThat(operation("/api/v1/inventory/{serialNumber}", "get")
                        .path("description")
                        .asString())
                .contains("Required permission: inventory:read; approved human client or pricing-service.");
        assertThat(operation("/api/v1/inventory", "get").path("description").asString())
                .contains("Required permission: inventory:list; approved human client only.");
        assertThat(operation("/api/v1/inventory-history", "get")
                        .path("description")
                        .asString())
                .contains("Required permission: inventory:history; approved human client only.");
        for (JsonNode operation : List.of(
                operation("/api/v1/inventory", "post"),
                operation("/api/v1/inventory/{serialNumber}", "put"),
                operation("/api/v1/inventory/{serialNumber}", "delete"))) {
            assertThat(operation.path("description").asString())
                    .contains("Required permission: inventory:manage; approved human client only.");
        }
        for (JsonNode operation :
                List.of(operation("/api/v1/inventory", "post"), operation("/api/v1/inventory/{serialNumber}", "put"))) {
            assertThat(operation.path("description").asString())
                    .contains("retains arbitrary defined status assignment");
        }
        JsonNode transition = operation("/api/v1/inventory/status", "patch");
        assertThat(transition.path("description").asString())
                .contains(
                        "Required UUID v4 key.",
                        "Completed outcomes replay for seven days without extending expiry.",
                        "A new business attempt requires a new key.",
                        "Required permission: inventory:manage for an approved human client,"
                                + " or inventory:reserve for reservation-service targeting only RESERVED.",
                        "Idempotency keys are scoped by verified (issuer, subject); authorization precedes replay.");
        assertThat(parameter(transition, "Idempotency-Key").path("description").asString())
                .contains("Exactly one canonical UUID v4; case insensitive.", "Scoped by verified (issuer, subject).")
                .doesNotContain("Global scope");
        for (JsonNode operation : operations()) {
            assertThat(operation.path("description").asString())
                    .contains("Permissions are API roles, not OAuth scopes.");
        }
    }

    @Test
    void documentsSharedAuthenticationAlternativesAndSecurityResponses() {
        JsonNode bearer = document.at("/components/securitySchemes/bearerJwt");
        assertThat(bearer.path("type").asString()).isEqualTo("http");
        assertThat(bearer.path("scheme").asString()).isEqualTo("bearer");
        assertThat(bearer.path("bearerFormat").asString()).isEqualTo("JWT");
        JsonNode oidc = document.at("/components/securitySchemes/inventoryOidc");
        assertThat(oidc.path("type").asString()).isEqualTo("oauth2");
        assertThat(names(oidc.path("flows"))).containsExactly("authorizationCode");
        assertThat(oidc.at("/flows/authorizationCode/tokenUrl").asString())
                .isEqualTo(com.rentflow.support.SignedJwtFixture.SHARED.issuer() + "/protocol/openid-connect/token");
        assertThat(names(oidc.at("/flows/authorizationCode/scopes"))).containsExactly("openid");
        for (JsonNode operation : operations()) {
            JsonNode security = operation.path("security");
            assertThat(security.size()).isEqualTo(2);
            assertThat(names(security.get(0))).containsExactly("bearerJwt");
            assertThat(names(security.get(1))).containsExactly("inventoryOidc");
            assertThat(security.get(0).path("bearerJwt").isArray()).isTrue();
            assertThat(security.get(0).path("bearerJwt").isEmpty()).isTrue();
            assertThat(security.get(1).path("inventoryOidc").isArray()).isTrue();
            assertThat(security.get(1).path("inventoryOidc").isEmpty()).isTrue();
            assertThat(operation.at("/responses/401/description").asString())
                    .isEqualTo("Valid bearer authentication required.");
            assertThat(operation.at("/responses/403/description").asString()).isEqualTo("Operation not permitted.");
            for (String code : List.of("401", "403")) {
                JsonNode response = operation.path("responses").path(code);
                assertThat(names(response.path("content"))).containsExactly(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                assertThat(response.at("/headers/WWW-Authenticate/schema/type").asString())
                        .isEqualTo("string");
                assertResponseSchema(operation, code, MediaType.APPLICATION_PROBLEM_JSON_VALUE, "ProblemResponse");
            }
        }
    }

    @Test
    void locksBusinessAndProblemSchemas() {
        assertSchemaProperties("InventoryItemDTO", INVENTORY_FIELDS);
        assertThat(texts(schema("InventoryItemDTO").path("required")))
                .containsExactlyInAnyOrderElementsOf(INVENTORY_FIELDS);

        JsonNode requestProperties = schema("InventoryItemDTO").path("properties");
        JsonNode serialNumber = resolved(requestProperties.path("serialNumber"));
        assertThat(serialNumber.path("minLength").asInt()).isEqualTo(1);
        assertThat(serialNumber.path("maxLength").asInt()).isEqualTo(64);
        assertThat(serialNumber.path("pattern").asString()).isEqualTo(InventoryItemDTO.SERIAL_NUMBER_PATTERN);
        assertThat(resolved(requestProperties.path("type")).path("minLength").asInt())
                .isEqualTo(1);
        assertThat(resolved(requestProperties.path("type")).path("maxLength").asInt())
                .isEqualTo(100);
        assertThat(resolved(requestProperties.path("name")).path("minLength").asInt())
                .isEqualTo(1);
        assertThat(resolved(requestProperties.path("name")).path("maxLength").asInt())
                .isEqualTo(200);
        assertThat(enumValues(requestProperties.path("status")))
                .containsExactlyInAnyOrderElementsOf(INVENTORY_STATUSES);
        assertThat(enumValues(schema("InventoryItemDTO").path("properties").path("status")))
                .containsExactlyInAnyOrderElementsOf(INVENTORY_STATUSES);
        assertSchemaProperties("InventoryStatusUpdateDTO", Set.of("serialNumber", "status"));
        assertThat(texts(schema("InventoryStatusUpdateDTO").path("required")))
                .containsExactlyInAnyOrder("serialNumber", "status");
        assertThat(enumValues(
                        schema("InventoryStatusUpdateDTO").path("properties").path("status")))
                .containsExactlyInAnyOrderElementsOf(INVENTORY_STATUSES);
        assertSchemaProperties(
                "InventoryStatusHistoryDTO", Set.of("serialNumber", "statusFrom", "statusTo", "timestamp"));
        assertThat(schema("InventoryStatusHistoryDTO").path("properties").has("id"))
                .isFalse();
        assertThat(texts(schema("InventoryStatusHistoryDTO").path("required")))
                .containsExactlyInAnyOrder("serialNumber", "statusFrom", "statusTo", "timestamp");
        assertThat(resolved(schema("InventoryStatusHistoryDTO")
                                .path("properties")
                                .path("timestamp"))
                        .path("format")
                        .asString())
                .isEqualTo("date-time");

        JsonNode pageResponse = resolved(
                responseSchema(operation("/api/v1/inventory", "get"), "200", MediaType.APPLICATION_JSON_VALUE));
        assertThat(names(pageResponse.path("properties"))).containsExactlyInAnyOrder("content", "page");
        JsonNode contentSchema = resolved(pageResponse.path("properties").path("content"));
        assertThat(contentSchema.path("type").asString()).isEqualTo("array");
        assertThat(contentSchema.path("items").path("$ref").asString()).endsWith("/InventoryItemDTO");
        JsonNode pageMetadata = resolved(pageResponse.path("properties").path("page"));
        assertThat(names(pageMetadata.path("properties")))
                .containsExactlyInAnyOrder("size", "number", "totalElements", "totalPages");
        JsonNode historyPageResponse = resolved(
                responseSchema(operation("/api/v1/inventory-history", "get"), "200", MediaType.APPLICATION_JSON_VALUE));
        assertThat(names(historyPageResponse.path("properties"))).containsExactlyInAnyOrder("content", "page");
        assertThat(resolved(historyPageResponse.path("properties").path("content"))
                        .path("items")
                        .path("$ref")
                        .asString())
                .endsWith("/InventoryStatusHistoryDTO");
        assertSchemaProperties(
                "ProblemResponse", Set.of("type", "title", "status", "detail", "instance", "code", "violations"));
        assertThat(texts(schema("ProblemResponse").path("required")))
                .containsExactlyInAnyOrder("type", "title", "status", "detail", "instance", "code");
        assertSchemaProperties("ViolationResponse", Set.of("field", "message"));
    }

    @Test
    void documentsPaginationFiltersSortingAndRequestBodies() {
        JsonNode list = operation("/api/v1/inventory", "get");
        assertThat(parameterNames(list))
                .containsExactlyInAnyOrder("page", "size", "status", "type", "sort", "direction");

        assertParameter(parameter(list, "page"), "0", "0", null);
        assertParameter(parameter(list, "size"), "20", "1", "100");
        assertThat(enumValues(parameter(list, "status").path("schema")))
                .containsExactlyInAnyOrderElementsOf(INVENTORY_STATUSES);
        assertThat(resolved(parameter(list, "type").path("schema"))
                        .path("minLength")
                        .asInt())
                .isEqualTo(1);
        assertThat(resolved(parameter(list, "type").path("schema"))
                        .path("maxLength")
                        .asInt())
                .isEqualTo(100);
        assertThat(resolved(parameter(list, "sort").path("schema"))
                        .path("default")
                        .asString())
                .isEqualTo("serialNumber");
        assertThat(enumValues(parameter(list, "sort").path("schema")))
                .containsExactlyInAnyOrder("serialNumber", "type", "name", "status");
        assertThat(resolved(parameter(list, "direction").path("schema"))
                        .path("default")
                        .asString())
                .isEqualTo("asc");
        assertThat(enumValues(parameter(list, "direction").path("schema"))).containsExactlyInAnyOrder("asc", "desc");

        JsonNode historyList = operation("/api/v1/inventory-history", "get");
        assertThat(parameterNames(historyList))
                .containsExactlyInAnyOrder("page", "size", "serialNumber", "sort", "direction");
        assertParameter(parameter(historyList, "page"), "0", "0", null);
        assertParameter(parameter(historyList, "size"), "20", "1", "100");
        assertThat(resolved(parameter(historyList, "serialNumber").path("schema"))
                        .path("maxLength")
                        .asInt())
                .isEqualTo(64);
        assertThat(resolved(parameter(historyList, "sort").path("schema"))
                        .path("default")
                        .asString())
                .isEqualTo("timestamp");
        assertThat(enumValues(parameter(historyList, "sort").path("schema")))
                .containsExactlyInAnyOrder("serialNumber", "statusFrom", "statusTo", "timestamp");
        assertThat(resolved(parameter(historyList, "direction").path("schema"))
                        .path("default")
                        .asString())
                .isEqualTo("desc");
        assertThat(enumValues(parameter(historyList, "direction").path("schema")))
                .containsExactlyInAnyOrder("asc", "desc");

        for (String method : List.of("get", "put", "delete")) {
            JsonNode serialParameter = parameter(operation("/api/v1/inventory/{serialNumber}", method), "serialNumber");
            assertThat(serialParameter.path("required").asBoolean()).isTrue();
            assertThat(resolved(serialParameter.path("schema")).path("pattern").asString())
                    .isEqualTo(InventoryItemDTO.SERIAL_NUMBER_PATTERN);
        }
        assertThat(schema("InventoryStatusUpdateDTO")
                        .at("/properties/serialNumber/pattern")
                        .asString())
                .isEqualTo(InventoryItemDTO.SERIAL_NUMBER_PATTERN);
        JsonNode batch = operation("/api/v1/inventory/status", "patch");
        assertThat(parameter(batch, "Idempotency-Key").path("required").asBoolean())
                .isTrue();
        assertThat(parameter(batch, "Idempotency-Key").path("in").asString()).isEqualTo("header");
        assertThat(batch.at("/requestBody/required").asBoolean()).isTrue();
        JsonNode batchSchema = batch.at("/requestBody/content/application~1json/schema");
        assertThat(batchSchema.path("type").asString()).isEqualTo("array");
        assertThat(batchSchema.path("minItems").asInt()).isEqualTo(1);
        assertThat(batchSchema.path("maxItems").asInt()).isEqualTo(100);
        assertThat(batchSchema.at("/items/$ref").asString()).isEqualTo("#/components/schemas/InventoryStatusUpdateDTO");
        assertSchemaProperties(
                "InventoryStatusTransitionProblemResponse",
                Set.of("type", "title", "status", "detail", "instance", "code", "failedItems"));
        assertThat(texts(schema("InventoryStatusTransitionProblemResponse").path("required")))
                .containsExactlyInAnyOrder("type", "title", "status", "detail", "instance", "code", "failedItems");
        assertSchemaProperties(
                "InventoryStatusTransitionFailureDTO", Set.of("index", "serialNumber", "status", "code", "message"));
        assertThat(texts(schema("InventoryStatusTransitionFailureDTO").path("required")))
                .containsExactlyInAnyOrder("index", "serialNumber", "status", "code", "message");

        assertRequestBodySchema(operation("/api/v1/inventory", "post"), "InventoryItemDTO");
        assertRequestBodySchema(operation("/api/v1/inventory/{serialNumber}", "put"), "InventoryItemDTO");
    }

    @Test
    void documentsSuccessAndApplicableProblemResponses() {
        JsonNode create = operation("/api/v1/inventory", "post");
        assertResponseCodes(create, "201", "400", "406", "409", "415", "500");
        assertResponseSchema(create, "201", MediaType.APPLICATION_JSON_VALUE, "InventoryItemDTO");
        assertThat(create.at("/responses/201/headers/Location/schema/format").asString())
                .isEqualTo("uri");

        JsonNode list = operation("/api/v1/inventory", "get");
        assertResponseCodes(list, "200", "400", "406", "500");
        JsonNode pageResponse = resolved(responseSchema(list, "200", MediaType.APPLICATION_JSON_VALUE));
        assertThat(names(pageResponse.path("properties"))).containsExactlyInAnyOrder("content", "page");

        JsonNode get = operation("/api/v1/inventory/{serialNumber}", "get");
        assertResponseCodes(get, "200", "400", "404", "406", "500");
        assertResponseSchema(get, "200", MediaType.APPLICATION_JSON_VALUE, "InventoryItemDTO");

        JsonNode replace = operation("/api/v1/inventory/{serialNumber}", "put");
        assertResponseCodes(replace, "200", "400", "404", "406", "415", "500");
        assertResponseSchema(replace, "200", MediaType.APPLICATION_JSON_VALUE, "InventoryItemDTO");

        JsonNode delete = operation("/api/v1/inventory/{serialNumber}", "delete");
        assertResponseCodes(delete, "204", "400", "404", "500");
        assertThat(delete.at("/responses/204").has("content")).isFalse();

        JsonNode transition = operation("/api/v1/inventory/status", "patch");
        assertResponseCodes(transition, "204", "400", "404", "406", "409", "415", "422", "500");
        assertThat(transition.at("/responses/204").has("content")).isFalse();

        JsonNode history = operation("/api/v1/inventory-history", "get");
        assertResponseCodes(history, "200", "400", "406", "500");
        JsonNode historyPage = resolved(responseSchema(history, "200", MediaType.APPLICATION_JSON_VALUE));
        assertThat(names(historyPage.path("properties"))).containsExactlyInAnyOrder("content", "page");

        assertProblemSchemas(create, Set.of("400", "406", "409", "415", "500"));
        assertProblemSchemas(list, Set.of("400", "406", "500"));
        assertProblemSchemas(get, Set.of("400", "404", "406", "500"));
        assertProblemSchemas(replace, Set.of("400", "404", "406", "415", "500"));
        assertProblemSchemas(delete, Set.of("400", "404", "500"));
        assertProblemSchemas(transition, Set.of("400", "406", "415", "422", "500"));
        for (String code : List.of("404")) {
            assertResponseSchema(
                    transition,
                    code,
                    MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                    "InventoryStatusTransitionProblemResponse");
        }
        assertThat(responseSchema(transition, "409", MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                        .path("anyOf"))
                .extracting(node -> node.path("$ref").asString())
                .containsExactlyInAnyOrder(
                        "#/components/schemas/ProblemResponse",
                        "#/components/schemas/InventoryStatusTransitionProblemResponse");
        for (String code : List.of("204", "404", "409")) {
            assertThat(transition.at("/responses/" + code + "/headers").has("Idempotency-Replayed"))
                    .isTrue();
            assertThat(transition.at("/responses/" + code + "/headers").has("Idempotency-Key-Expires-At"))
                    .isTrue();
        }
        assertThat(transition.at("/responses/409/headers").has("Retry-After")).isTrue();
        assertProblemSchemas(history, Set.of("400", "406", "500"));
    }

    @Test
    void publishesSchemaConformingExamplesAndInteractiveSwaggerUi() throws Exception {
        JsonNode inventoryExample = schemaExample("InventoryItemDTO");
        assertExampleMatchesSchema(inventoryExample, schema("InventoryItemDTO"));
        assertThat(inventoryExample.path("serialNumber").asString()).isEqualTo("DRILL-001");
        assertThat(inventoryExample.path("status").asString()).isEqualTo("AVAILABLE");

        JsonNode problemExample = schemaExample("ProblemResponse");
        assertExampleMatchesSchema(problemExample, schema("ProblemResponse"));
        assertThat(problemExample.path("type").asString()).isEqualTo("urn:rentflow:problem:validation-failed");
        assertThat(problemExample.path("code").asString()).isEqualTo("VALIDATION_FAILED");

        String redirect = mockMvc.perform(get("/swagger-ui.html"))
                .andExpect(status().is3xxRedirection())
                .andReturn()
                .getResponse()
                .getRedirectedUrl();
        assertThat(redirect).isNotBlank();
        mockMvc.perform(get(redirect))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML));
    }

    private JsonNode operation(String path, String method) {
        return document.path("paths").path(path).path(method);
    }

    private List<JsonNode> operations() {
        return List.of(
                operation("/api/v1/inventory", "post"),
                operation("/api/v1/inventory", "get"),
                operation("/api/v1/inventory/{serialNumber}", "get"),
                operation("/api/v1/inventory/{serialNumber}", "put"),
                operation("/api/v1/inventory/{serialNumber}", "delete"),
                operation("/api/v1/inventory/status", "patch"),
                operation("/api/v1/inventory-history", "get"));
    }

    private JsonNode schema(String name) {
        return document.at("/components/schemas/" + name);
    }

    private void assertSchemaProperties(String name, Set<String> expected) {
        assertThat(names(schema(name).path("properties"))).containsExactlyInAnyOrderElementsOf(expected);
    }

    private Set<String> names(JsonNode object) {
        return new LinkedHashSet<>(object.propertyNames());
    }

    private Set<String> texts(JsonNode array) {
        Set<String> values = new LinkedHashSet<>();
        array.forEach(node -> values.add(node.asString()));
        return values;
    }

    private Set<String> enumValues(JsonNode rawSchema) {
        JsonNode valueSchema = resolved(rawSchema);
        Set<String> values = texts(valueSchema.path("enum"));
        for (String composition : List.of("allOf", "anyOf", "anyOf")) {
            valueSchema.path(composition).forEach(schema -> values.addAll(enumValues(schema)));
        }
        return values;
    }

    private JsonNode resolved(JsonNode schema) {
        String reference = schema.path("$ref").asString();
        return reference.isEmpty() ? schema : document.at(reference.substring(1));
    }

    private Set<String> parameterNames(JsonNode operation) {
        Set<String> names = new LinkedHashSet<>();
        operation
                .path("parameters")
                .forEach(parameter -> names.add(parameter.path("name").asString()));
        return names;
    }

    private JsonNode parameter(JsonNode operation, String name) {
        for (JsonNode parameter : operation.path("parameters")) {
            if (name.equals(parameter.path("name").asString())) {
                return parameter;
            }
        }
        throw new AssertionError("Missing OpenAPI parameter: " + name);
    }

    private void assertParameter(JsonNode parameter, String defaultValue, String minimum, String maximum) {
        JsonNode parameterSchema = resolved(parameter.path("schema"));
        assertThat(parameterSchema.path("default").asString()).isEqualTo(defaultValue);
        assertThat(parameterSchema.path("minimum").asString()).isEqualTo(minimum);
        if (maximum == null) {
            assertThat(parameterSchema.has("maximum")).isFalse();
        } else {
            assertThat(parameterSchema.path("maximum").asString()).isEqualTo(maximum);
        }
    }

    private void assertRequestBodySchema(JsonNode operation, String schemaName) {
        assertThat(operation.at("/requestBody/required").asBoolean()).isTrue();
        assertThat(operation
                        .at("/requestBody/content/application~1json/schema/$ref")
                        .asString())
                .endsWith("/" + schemaName);
    }

    private void assertResponseCodes(JsonNode operation, String... responseCodes) {
        assertThat(names(operation.path("responses")))
                .containsExactlyInAnyOrderElementsOf(java.util.stream.Stream.concat(
                                java.util.Arrays.stream(responseCodes), java.util.stream.Stream.of("401", "403"))
                        .toList());
    }

    private void assertResponseSchema(JsonNode operation, String status, String mediaType, String schemaName) {
        assertThat(responseSchema(operation, status, mediaType).path("$ref").asString())
                .endsWith("/" + schemaName);
    }

    private JsonNode responseSchema(JsonNode operation, String status, String mediaType) {
        String escapedMediaType = mediaType.replace("/", "~1");
        return operation.at("/responses/" + status + "/content/" + escapedMediaType + "/schema");
    }

    private void assertProblemSchemas(JsonNode operation, Set<String> responseCodes) {
        for (String responseCode : responseCodes) {
            assertResponseSchema(operation, responseCode, MediaType.APPLICATION_PROBLEM_JSON_VALUE, "ProblemResponse");
        }
    }

    private JsonNode schemaExample(String schemaName) throws Exception {
        JsonNode example = schema(schemaName).path("example");
        if (example.isMissingNode() && schema(schemaName).path("examples").isArray()) {
            example = schema(schemaName).path("examples").get(0);
        }
        assertThat(example.isMissingNode()).isFalse();
        if (example.isString()) {
            return objectMapper.readTree(example.asString());
        }
        return example;
    }

    private void assertExampleMatchesSchema(JsonNode example, JsonNode rawSchema) {
        JsonNode exampleSchema = resolved(rawSchema);
        if (exampleSchema.has("properties")) {
            assertThat(example.isObject()).isTrue();
            assertThat(names(example)).isSubsetOf(names(exampleSchema.path("properties")));
            assertThat(names(example)).containsAll(texts(exampleSchema.path("required")));
            example.forEachEntry((name, value) -> assertExampleMatchesSchema(
                    value, exampleSchema.path("properties").path(name)));
            return;
        }
        if ("array".equals(exampleSchema.path("type").asString())) {
            assertThat(example.isArray()).isTrue();
            example.forEach(item -> assertExampleMatchesSchema(item, exampleSchema.path("items")));
            return;
        }
        if ("integer".equals(exampleSchema.path("type").asString())) {
            assertThat(example.isIntegralNumber()).isTrue();
            return;
        }
        if ("string".equals(exampleSchema.path("type").asString())) {
            assertThat(example.isString()).isTrue();
            Set<String> allowedValues = enumValues(exampleSchema);
            if (!allowedValues.isEmpty()) {
                assertThat(allowedValues).contains(example.asString());
            }
        }
    }
}
