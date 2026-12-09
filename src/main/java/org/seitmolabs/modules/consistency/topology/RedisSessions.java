package org.seitmolabs.modules.consistency.topology;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import io.netty.channel.Channel;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.CommandData;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.protocol.RedisCommands;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.stereotype.Component;

@Component
public class RedisSessions {

    private final Redisson redisson;

    public RedisSessions(RedissonClient client) {
        this.redisson = (Redisson) client;
    }

    /**
     * A scoped socket from the existing primary client. Closing it clears WATCH and any
     * unfinished MULTI. A lost socket must never replay a transaction on a new channel.
     */
    public <T> T execute(Function<Session, T> operation) {
        var primary = redisson.getCommandExecutor().getConnectionManager().getWriteEntry(0).getClient();
        var connection = primary.connect();
        try {
            return operation.apply(new Session(connection.getChannel(), primary.getCommandTimeout()));
        } finally {
            connection.close();
        }
    }

    public record Session(Channel channel, long commandTimeoutMs) {

        public <T> T command(RedisCommand<T> command, Object... args) {
            return send(commandTimeoutMs, command, args);
        }

        public long waitForReplicas(int count, long timeoutMs) {
            return send(timeoutMs + commandTimeoutMs, RedisCommands.WAIT, count, timeoutMs).longValue();
        }

        private <T> T send(long timeoutMs, RedisCommand<T> command, Object... args) {
            var response = new CompletableFuture<T>();
            channel.writeAndFlush(new CommandData<>(response, StringCodec.INSTANCE, command, args))
                    .addListener(write -> {
                        if (!write.isSuccess()) {
                            response.completeExceptionally(write.cause());
                        }
                    });

            try {
                return response.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new RedisSystemException("Команда Redis прервана: " + command.getName(), exception);
            } catch (ExecutionException exception) {
                throw new RedisSystemException("Ошибка Redis: " + command.getName(), exception.getCause());
            } catch (TimeoutException exception) {
                throw new QueryTimeoutException("Redis не ответил на " + command.getName(), exception);
            }
        }
    }
}
