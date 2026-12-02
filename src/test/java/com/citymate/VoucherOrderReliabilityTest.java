package com.citymate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.query.QueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.UpdateChainWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.citymate.dto.UserDTO;
import com.citymate.entity.SeckillVoucher;
import com.citymate.entity.Voucher;
import com.citymate.entity.VoucherOrder;
import com.citymate.mapper.SeckillVoucherMapper;
import com.citymate.mapper.VoucherOrderMapper;
import com.citymate.service.ISeckillService;
import com.citymate.service.ISeckillVoucherService;
import com.citymate.service.IVoucherService;
import com.citymate.service.impl.VoucherOrderServiceImpl;
import com.citymate.utils.UserHolder;
import java.io.Serializable;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class VoucherOrderReliabilityTest {
  static class RecordingTransactions extends AbstractPlatformTransactionManager {
    int commits;
    int rollbacks;

    @Override
    protected Object doGetTransaction() {
      return new Object();
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {}

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
      commits++;
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
      rollbacks++;
    }
  }

  @Test
  void nonexistentOrdinaryVoucherDoesNotCommitItsSerializationSlot() {
    Service service = new Service();
    RLock lock = mock(RLock.class);
    when(lock.tryLock()).thenReturn(true);
    RedissonClient redis = mock(RedissonClient.class);
    when(redis.getLock(anyString())).thenReturn(lock);
    IVoucherService vouchers = mock(IVoucherService.class);
    VoucherOrderMapper mapper = mock(VoucherOrderMapper.class);
    RecordingTransactions manager = new RecordingTransactions();
    ReflectionTestUtils.setField(service, "redissonClient", redis);
    ReflectionTestUtils.setField(service, "voucherService", vouchers);
    ReflectionTestUtils.setField(service, "baseMapper", mapper);
    ReflectionTestUtils.setField(service, "transactionTemplate", new TransactionTemplate(manager));
    UserDTO user = new UserDTO();
    user.setId(7L);
    UserHolder.saveUser(user);
    try {
      assertFalse(service.orderOrdinaryVoucher(999L).getSuccess());
      assertEquals(1, manager.rollbacks);
      assertEquals(0, manager.commits);
    } finally {
      UserHolder.removeUser();
    }
  }

  static class Service extends VoucherOrderServiceImpl {
    VoucherOrder existing;
    boolean saveResult = true;

    @SuppressWarnings("unchecked")
    QueryChainWrapper<VoucherOrder> candidates = mock(QueryChainWrapper.class, RETURNS_SELF);

    @SuppressWarnings("unchecked")
    LambdaQueryChainWrapper<VoucherOrder> personal =
        mock(LambdaQueryChainWrapper.class, RETURNS_SELF);

    @Override
    public VoucherOrder getById(Serializable id) {
      return existing;
    }

    @Override
    public QueryChainWrapper<VoucherOrder> query() {
      return candidates;
    }

    @Override
    public LambdaQueryChainWrapper<VoucherOrder> lambdaQuery() {
      return personal;
    }

    @Override
    public boolean save(VoucherOrder order) {
      return saveResult;
    }

    void consume(VoucherOrder order) {
      createVoucherOrder(order);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void persistenceFailureRollsBackAndDuplicateDeliveryDoesNotDeductAgain() {
    Service service = new Service();
    ISeckillService coordinator = mock(ISeckillService.class);
    when(coordinator.lockReservationForFulfillment(any())).thenReturn(true);
    ISeckillVoucherService stock = mock(ISeckillVoucherService.class);
    UpdateChainWrapper<SeckillVoucher> update = mock(UpdateChainWrapper.class, RETURNS_SELF);
    when(stock.update()).thenReturn(update);
    when(update.update()).thenReturn(true);
    SeckillVoucherMapper frozen = mock(SeckillVoucherMapper.class);
    when(frozen.selectFrozenTerms(9L)).thenReturn(new Voucher().setId(9L).setPayValue(0L));
    PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    TransactionStatus status = mock(TransactionStatus.class);
    when(manager.getTransaction(any())).thenReturn(status);
    ReflectionTestUtils.setField(service, "coordinator", coordinator);
    ReflectionTestUtils.setField(service, "seckillVoucherService", stock);
    ReflectionTestUtils.setField(service, "seckillVoucherMapper", frozen);
    ReflectionTestUtils.setField(service, "transactionTemplate", new TransactionTemplate(manager));
    VoucherOrder order = new VoucherOrder().setId(88L).setUserId(7L).setVoucherId(9L);
    service.saveResult = false;
    assertThrows(IllegalStateException.class, () -> service.consume(order));
    verify(manager).rollback(status);
    reset(stock, manager);
    when(manager.getTransaction(any())).thenReturn(status);
    service.existing = order;
    service.consume(order);
    verifyNoInteractions(stock);
    verify(manager).commit(status);
  }

  @Test
  void terminalReservationSkipsStockAndRedisLocks() {
    Service service = new Service();
    RedissonClient redis = mock(RedissonClient.class);
    ISeckillService coordinator = mock(ISeckillService.class);
    ISeckillVoucherService stock = mock(ISeckillVoucherService.class);
    RecordingTransactions manager = new RecordingTransactions();
    ReflectionTestUtils.setField(service, "redissonClient", redis);
    ReflectionTestUtils.setField(service, "coordinator", coordinator);
    ReflectionTestUtils.setField(service, "seckillVoucherService", stock);
    ReflectionTestUtils.setField(service, "transactionTemplate", new TransactionTemplate(manager));
    VoucherOrder order = new VoucherOrder().setId(88L).setUserId(7L).setVoucherId(9L);
    service.consume(order);
    verify(coordinator).lockReservationForFulfillment(order);
    verifyNoInteractions(redis, stock);
    assertEquals(1, manager.commits);
  }

  @Test
  @SuppressWarnings("unchecked")
  void personalReadsAlwaysUseAuthenticatedOwnerAndHeldStatus() {
    Service service = new Service();
    UserDTO user = new UserDTO();
    user.setId(7L);
    UserHolder.saveUser(user);
    when(service.personal.page(any(Page.class))).thenReturn(new Page<VoucherOrder>(1, 20, 0));
    try {
      assertTrue(service.queryMyOrders(1, true).getSuccess());
      verify(service.personal).eq(any(), eq(7L));
      verify(service.personal).eq(any(), eq(2));
      assertFalse(service.queryMyOrders(0, false).getSuccess());
    } finally {
      UserHolder.removeUser();
    }
  }
}
