package com.example.service.impl;

import com.example.mapper.AIChatMessageMapper;
import com.example.po.pojo.AIChatMessage;
import com.example.common.utils.ChatMessageUtils;
import com.example.repository.RedisChatMemoryStore;
import com.example.service.AIChatMessageService;
import dev.langchain4j.data.message.ChatMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static com.example.common.constants.RedisConstants.AI_CHAT_HISTORY_PREFIX;
import static com.example.common.constants.RedisConstants.AI_CHAT_SESSION_ID_PREFIX;

/**
 * AI 聊天消息服务实现类
 * 核心功能：
 * 1. 实时保存会话元数据到 ai_chat_session 表
 * 2. 异步归档对话内容到 ai_chat_message 表（避免影响实时性能）
 * 3. 支持向量化处理和个性化推荐的数据准备
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AIChatMessageServiceImpl implements AIChatMessageService {

    /** SCAN 每批的提示条数，只是给 Redis 的 hint，不保证一次正好返回这么多 */
    private static final int SCAN_BATCH_SIZE = 200;

    private final AIChatMessageMapper chatMessageMapper;

    private final StringRedisTemplate redisTemplate;

    @Autowired
    private RedisChatMemoryStore redisChatMemory;


    /**
     * 保存消息
     * @param message 消息对象
     * @return 是否保存成功
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean saveMessage(AIChatMessage message) {
        try {
            // 补齐内容指纹，与归档任务共用同一套去重口径
            if (message.getContentHash() == null) {
                message.setContentHash(ChatMessageUtils.contentHash(
                        message.getSessionId(), message.getRole(), message.getContent()));
            }

            log.info("开始保存消息，sessionId: {}, role: {}, content: {}",
                message.getSessionId(), message.getRole(), message.getContent());

            int result = chatMessageMapper.insert(message);
            log.info("保存消息成功，影响行数: {}, messageId: {}, sessionId: {}",
                result, message.getMessageId(), message.getSessionId());

            return result > 0;
        } catch (DuplicateKeyException e) {
            // 同一会话、同一角色的相同内容视为重复消息，当作已保存处理
            log.info("消息已存在，跳过写入，sessionId: {}, contentHash: {}",
                message.getSessionId(), message.getContentHash());
            return true;
        } catch (Exception e) {
            log.error("保存消息失败，sessionId: {}, role: {}",
                message.getSessionId(), message.getRole(), e);
            return false;
        }
    }

    /**
     * 批量保存消息
     * @param messages 消息列表
     * @return 保存成功的消息数量
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int batchSaveMessages(List<AIChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }

        try {
            int totalInserted = chatMessageMapper.batchInsert(messages);
            log.info("批量保存消息成功，总数：{}", totalInserted);
            return totalInserted;
        } catch (Exception e) {
            log.error("批量保存消息失败", e);
            throw new RuntimeException("批量保存失败", e);
        }
    }

    /**
     * 根据会话 ID 查询消息列表
     * @param sessionId 会话 ID
     * @param userId 用户 ID
     * @return 消息列表
     */
    @Override
    public List<AIChatMessage> getMessagesBySessionId(String sessionId, Long userId) {
        log.info("查询消息，sessionId: {}, userId: {}", sessionId, userId);

        try {
            List<AIChatMessage> result = chatMessageMapper.selectBySessionId(sessionId);
            log.info("查询结果：{} 条消息", result != null ? result.size() : 0);
            if (result != null && !result.isEmpty()) {
                log.info("第一条消息 ID: {}, role: {}", result.get(0).getMessageId(), result.get(0).getRole());
            }
            return result != null ? result : List.of();
        } catch (Exception e) {
            log.error("查询消息失败，sessionId: {}", sessionId, e);
            return List.of();
        }
    }

    /**
     * 根据用户 ID 查询用户历史消息
     * @param userId 用户 ID
     * @param limit 查询数量限制
     * @return 历史消息列表
     **/
    @Override
    public List<AIChatMessage> getUserHistoryMessages(Long userId, Integer limit) {
        try {
            return chatMessageMapper.selectUserHistoryMessages(userId, limit);
        } catch (Exception e) {
            log.error("查询用户历史消息失败", e);
            return List.of();
        }
    }

    /**
     * 更新消息的向量嵌入
     * @param messageId 消息 ID
     * @param embedding 向量嵌入
     * @return 是否更新成功
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean updateEmbedding(Long messageId, String embedding) {
        try {
            AIChatMessage message = chatMessageMapper.selectById(messageId);
            if (message == null) {
                log.warn("消息不存在，messageId: {}", messageId);
                return false;
            }

            message.setEmbedding(embedding);
            int result = chatMessageMapper.updateById(message);

            log.info("更新向量嵌入成功，messageId: {}", messageId);
            return result > 0;
        } catch (Exception e) {
            log.error("更新向量嵌入失败", e);
            return false;
        }
    }

    /**
     * 批量更新消息的关键词和主题
     * @param messageId 消息 ID
     * @param keywords 关键词
     * @param topicCategory 主题分类
     * @return 是否更新成功
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean updateKeywordsAndTopic(Long messageId, String keywords, Integer topicCategory) {
        try {
            //查询消息是否存在
            AIChatMessage message = chatMessageMapper.selectById(messageId);
            if (message == null) {
                log.warn("消息不存在，messageId: {}", messageId);
                return false;
            }
            //更新关键词和主题
            message.setKeywords(keywords);
            message.setTopicCategory(topicCategory);
            int result = chatMessageMapper.updateById(message);

            log.info("更新关键词和主题成功，messageId: {}", messageId);
            return result > 0;
        } catch (Exception e) {
            log.error("更新关键词和主题失败", e);
            return false;
        }
    }

    /**
     * 批量更新消息的的情感分析结果
     * @param messageId 消息 ID
     * @param sentiment 情感分析结果
     * @return 是否更新成功
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean updateSentiment(Long messageId, String sentiment) {
        try {
            AIChatMessage message = chatMessageMapper.selectById(messageId);
            if (message == null) {
                log.warn("消息不存在，messageId: {}", messageId);
                return false;
            }
            //更新情感分析结果
            message.setSentiment(sentiment);
            int result = chatMessageMapper.updateById(message);

            log.info("更新情感分析成功，messageId: {}", messageId);
            return result > 0;
        } catch (Exception e) {
            log.error("更新情感分析失败", e);
            return false;
        }
    }

    /**
     * 定时异步归档：把 Redis 里存在的会话上下文窗口批量补写进 MySQL。
     *
     * <p>定位是"异步补写"，不是冷热分层的主通道——用户消息在 Controller 里已经同步落库，
     * 这里主要补 AI 回复（SSE 流式，流结束时才拿得到完整文本）。
     *
     * <p>驱动源是 Redis 的 key 本身，不是 {@code ai_chat_session.last_active_time}：
     * 用户聊完最后一轮就不再请求，时间戳会冻在那一刻，按时间窗扫就会永远漏掉这一轮。
     * 扫 key 则天然不会漏——key 还在就一定会被扫到。
     *
     * <p>归档只读不删，热数据靠 TTL 自然老化；见 {@link #archiveSessionMessages(String)}。
     */
    @Scheduled(cron = "0 */5 * * * ?")
    public void scheduledArchiveMessages() {
        log.info("开始执行定时任务：归档聊天消息");

        try {
            // 1. 扫描 Redis 里实际存在的会话上下文 key
            List<String> sessionIds = scanChatHistorySessionIds();
            log.info("扫描到 {} 个会话上下文 key", sessionIds.size());

            if (sessionIds.isEmpty()) {
                log.info("没有待归档的会话，跳过本次归档");
                return;
            }

            // 2. 遍历每个会话，读取窗口消息并归档；单个会话失败不影响其他会话
            int totalArchived = 0;
            for (String sessionId : sessionIds) {
                totalArchived += archiveSessionMessages(sessionId);
            }

            log.info("定时归档任务执行完成，共处理 {} 个会话、影响 {} 行", sessionIds.size(), totalArchived);
        } catch (Exception e) {
            log.error("定时归档任务执行失败", e);
        }
    }

    /**
     * 归档单个会话的消息
     *
     * @param sessionId 会话 ID
     * @return 批量保存的影响行数
     */
    private int archiveSessionMessages(String sessionId) {
        try {
            // 用 peekMessages 而不是 getMessages：后者未命中会触发冷存储回填，
            // 归档就会读到刚抄回来的老数据，变成"把 DB 抄回 DB"。
            List<ChatMessage> messages = redisChatMemory.peekMessages(sessionId);

            if (messages.isEmpty()) {
                log.debug("会话没有新消息，sessionId: {}", sessionId);
                return 0;
            }

            // 转换为 AIChatMessage 实体
            List<AIChatMessage> chatMessages = messages.stream()
                    .map(msg -> convertToAIChatMessage(msg, sessionId))
                    .toList();

            // 批量保存到数据库
            if (!chatMessages.isEmpty()) {
                // 注意：返回的是 MyBatis 的 affected rows。连接串没开 useAffectedRows，
                // Connector/J 默认走 FOUND_ROWS 语义，ON DUPLICATE KEY 命中的重复行同样计 1，
                // 所以这个数只当日志参考，不能拿来判断"有没有真的新增"。
                int saved = batchSaveMessages(chatMessages);
                log.info("归档会话消息成功，sessionId: {}, 影响行数 {}", sessionId, saved);
                // 只读不删：把归档和用户正在进行的对话隔离开。删了会导致
                // ① 读全量与删全量之间新写入的消息被一刀切掉；
                // ② 该会话下一次请求必然未命中、必然回填一次。
                // Redis 里本来就只是 20 条的上下文窗口，靠 TTL 自然老化即可。
                return saved;
            }
        } catch (Exception e) {
            log.error("归档会话消息失败，sessionId: {}", sessionId, e);
        }
        return 0;
    }

    /**
     * 扫描 Redis 里所有会话上下文 key，返回会话 ID。
     *
     * <p>为什么不用 {@code KEYS chat:history:*}：KEYS 是 O(N) 全库遍历且会阻塞单线程，
     * key 一多就会把 Redis 卡住。SCAN 是游标式增量遍历，每次只返回一小批，
     * 遍历期间不阻塞其他命令（虽然也不保证不漏不重，但归档每轮都会重扫，重复不影响正确性）。
     *
     * <p>为什么 pattern 要带 {@code chat_}：同一个前缀下还有用户会话列表的 ZSet
     * （{@code chat:history:chat:{userId}}），不加前缀会把它当 List 读。
     */
    private List<String> scanChatHistorySessionIds() {
        List<String> sessionIds = new ArrayList<>();

        ScanOptions options = ScanOptions.scanOptions()
                .match(AI_CHAT_HISTORY_PREFIX + AI_CHAT_SESSION_ID_PREFIX + "*")
                .count(SCAN_BATCH_SIZE)
                .build();

        try (Cursor<String> cursor = redisTemplate.scan(options)) {
            while (cursor.hasNext()) {
                String key = cursor.next();
                String sessionId = key.substring(AI_CHAT_HISTORY_PREFIX.length());
                if (!sessionId.isEmpty()) {
                    sessionIds.add(sessionId);
                }
            }
        } catch (Exception e) {
            log.error("扫描会话上下文 key 失败", e);
        }

        return sessionIds;
    }

    /**
     * 转换 LangChain4j 的 ChatMessage 到 AIChatMessage（对象转化）
     *
     * <p>正文取可读文本而不是 {@code message.toString()}，否则历史记录里会显示成
     * {@code UserMessage { contents = [TextContent { text = "..." }] }}。
     *
     * @param message LangChain4j 消息
     * @param sessionId 会话 ID
     * @return AIChatMessage
     */
    private AIChatMessage convertToAIChatMessage(ChatMessage message, String sessionId) {
        String role = message.type().name().toLowerCase();
        String text = ChatMessageUtils.plainText(message);
        return AIChatMessage.builder()
                .sessionId(sessionId)
                .role(role)
                .content(text)
                .contentHash(ChatMessageUtils.contentHash(sessionId, role, text))
                .messageType("text")
                .createTime(LocalDateTime.now())
                .build();
    }
}