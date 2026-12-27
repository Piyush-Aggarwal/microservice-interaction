package com.example.app1;

import com.azure.cosmos.CosmosClient;
import com.azure.cosmos.CosmosClientBuilder;
import com.azure.cosmos.CosmosContainer;
import com.azure.cosmos.models.CosmosItemRequestOptions;
import com.azure.cosmos.models.PartitionKey;
import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import com.azure.messaging.servicebus.ServiceBusMessage;
import com.azure.messaging.servicebus.ServiceBusReceiverClient;
import com.azure.messaging.servicebus.ServiceBusSenderClient;
import com.azure.messaging.servicebus.models.ServiceBusReceiveMode;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

/**
 * One round trip each against a queue, a topic and a table, to prove a deployment wired them up.
 * AWS is used when its setting is present, otherwise Azure. A test app: these endpoints are
 * unauthenticated and each call writes something.
 */
@RestController
@RequestMapping("/cloud")
public class CloudResourcesController {

    private final Environment env;

    public CloudResourcesController(Environment env) {
        this.env = env;
    }

    /** Sends a message and receives one back. */
    @GetMapping("/queue")
    public String queue() {
        String body = "hello-" + UUID.randomUUID();
        String queueUrl = env.getProperty("SQS_QUEUE_URL");
        if (queueUrl != null) {
            try (SqsClient sqs = SqsClient.create()) {
                sqs.sendMessage(r -> r.queueUrl(queueUrl).messageBody(body));
                for (Message message : sqs.receiveMessage(r -> r.queueUrl(queueUrl).waitTimeSeconds(10)).messages()) {
                    sqs.deleteMessage(r -> r.queueUrl(queueUrl).receiptHandle(message.receiptHandle()));
                    return "SQS OK: sent " + body + ", received " + message.body();
                }
                return "SQS sent " + body + " but received nothing within 10s";
            }
        }
        String connection = required("SERVICEBUS_QUEUE_CONNECTION_STRING");
        String name = required("SERVICEBUS_QUEUE_NAME");
        try (ServiceBusSenderClient sender = serviceBus(connection).sender().queueName(name).buildClient();
                ServiceBusReceiverClient receiver = serviceBus(connection).receiver().queueName(name)
                        .receiveMode(ServiceBusReceiveMode.RECEIVE_AND_DELETE).buildClient()) {
            sender.sendMessage(new ServiceBusMessage(body));
            return receive(receiver, "Service Bus queue", body);
        }
    }

    /** Publishes to the topic. On Azure it also reads the message back from the subscription. */
    @GetMapping("/topic")
    public String topic() {
        String body = "hello-" + UUID.randomUUID();
        String topicArn = env.getProperty("SNS_TOPIC_ARN");
        if (topicArn != null) {
            try (SnsClient sns = SnsClient.create()) {
                String messageId = sns.publish(r -> r.topicArn(topicArn).message(body)).messageId();
                return "SNS OK: published " + body + " as " + messageId;
            }
        }
        String connection = required("SERVICEBUS_TOPIC_CONNECTION_STRING");
        String topic = required("SERVICEBUS_TOPIC_NAME");
        String subscription = required("SERVICEBUS_SUBSCRIPTION_NAME");
        try (ServiceBusSenderClient sender = serviceBus(connection).sender().topicName(topic).buildClient();
                ServiceBusReceiverClient receiver = serviceBus(connection).receiver().topicName(topic)
                        .subscriptionName(subscription)
                        .receiveMode(ServiceBusReceiveMode.RECEIVE_AND_DELETE).buildClient()) {
            sender.sendMessage(new ServiceBusMessage(body));
            return receive(receiver, "Service Bus topic", body);
        }
    }

    /** Writes an item and reads it back. */
    @GetMapping("/table")
    public String table() {
        String id = UUID.randomUUID().toString();
        String table = env.getProperty("DYNAMODB_TABLE_NAME");
        if (table != null) {
            try (DynamoDbClient dynamo = DynamoDbClient.create()) {
                Map<String, AttributeValue> key = Map.of("id", AttributeValue.fromS(id));
                dynamo.putItem(r -> r.tableName(table).item(key));
                boolean found = dynamo.getItem(r -> r.tableName(table).key(key).consistentRead(true)).hasItem();
                return found ? "DynamoDB OK: wrote and read " + id : "DynamoDB wrote " + id + " but did not find it";
            }
        }
        try (CosmosClient cosmos = new CosmosClientBuilder()
                .endpoint(required("COSMOS_ENDPOINT"))
                .key(required("COSMOS_KEY"))
                .gatewayMode()
                .buildClient()) {
            CosmosContainer container = cosmos.getDatabase(required("COSMOS_DATABASE"))
                    .getContainer(required("COSMOS_CONTAINER"));
            container.createItem(Map.of("id", id), new PartitionKey(id), new CosmosItemRequestOptions());
            container.readItem(id, new PartitionKey(id), Map.class);
            return "Cosmos DB OK: wrote and read " + id;
        }
    }

    private static ServiceBusClientBuilder serviceBus(String connection) {
        return new ServiceBusClientBuilder().connectionString(connection);
    }

    private static String receive(ServiceBusReceiverClient receiver, String what, String sent) {
        return receiver.receiveMessages(1, Duration.ofSeconds(10)).stream()
                .findFirst()
                .map(message -> what + " OK: sent " + sent + ", received " + message.getBody())
                .orElse(what + " sent " + sent + " but received nothing within 10s");
    }

    private String required(String name) {
        String value = env.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, name + " is not set");
        }
        return value;
    }
}
