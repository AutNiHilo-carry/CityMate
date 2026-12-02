"""Verify both Outbox lanes reclaim the same events after a real process kill."""
import argparse
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import time


spec = importlib.util.spec_from_file_location(
    'recovery', Path(__file__).with_name('verify-process-recovery.py'))
recovery = importlib.util.module_from_spec(spec)
spec.loader.exec_module(recovery)
SKU = 980703
GATES = ('p6_relay_lane_0', 'p6_relay_lane_1')


def await_value(read, ready, seconds, description):
    deadline = time.monotonic() + seconds
    last = None
    while time.monotonic() < deadline:
        last = read()
        if ready(last):
            return last
        time.sleep(.2)
    raise AssertionError((description, last))


class RelayGate(recovery.DatabaseGate):
    def __init__(self, helper):
        self.helper = helper
        self.marker = GATES[0]
        self.connection_id = None
        statement = f"SELECT GET_LOCK('{GATES[0]}',0),GET_LOCK('{GATES[1]}',0); DO SLEEP(240)"
        self.process = subprocess.Popen(['docker','exec',recovery.PROJECT+'-mysql-1','mysql',
            '-uroot','-pisolation_test_only','--batch','--raw','--skip-column-names',
            'hmdp_optimization_test','-e',statement],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        try:
            owners = await_value(lambda:helper.sql(
                f"SELECT IS_USED_LOCK('{GATES[0]}'),IS_USED_LOCK('{GATES[1]}')").split('\t'),
                lambda x:len(x)==2 and x[0].isdigit() and x[0]==x[1],15,'Both relay gates were not held')
            self.connection_id = int(owners[0])
        except Exception:
            self.release()
            raise

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.release()
        assert self.helper.sql(f"SELECT IS_USED_LOCK('{GATES[1]}')") == 'NULL'


def blocked_lanes(helper):
    return helper.sql(f"""SELECT OBJECT_NAME FROM performance_schema.metadata_locks
      WHERE OBJECT_TYPE='USER LEVEL LOCK' AND LOCK_STATUS='PENDING'
      AND OBJECT_NAME IN ('{GATES[0]}','{GATES[1]}') ORDER BY OBJECT_NAME""").splitlines()


def events(helper):
    rows = helper.sql(f"""SELECT JSON_OBJECT('eventId',CAST(b.id AS CHAR),
        'orderId',CAST(b.aggregate_id AS CHAR),'state',b.state,'leaseOwner',b.lease_owner,
        'leaseUntilEpochMs',CAST(UNIX_TIMESTAMP(b.lease_until)*1000 AS UNSIGNED),
        'checkedAtEpochMs',CAST(UNIX_TIMESTAMP(NOW(3))*1000 AS UNSIGNED),
        'attempts',b.attempts,'consumeAttempts',b.consume_attempts,'sent',b.sent_at IS NOT NULL,
        'sentAtEpochMs',CAST(UNIX_TIMESTAMP(b.sent_at)*1000 AS UNSIGNED),
        'nextAttemptEpochMs',CAST(UNIX_TIMESTAMP(b.next_attempt_at)*1000 AS UNSIGNED))
      FROM tb_business_outbox b JOIN tb_seckill_reservation r ON r.order_id=b.aggregate_id
      WHERE r.voucher_id={SKU} AND b.kind='SECKILL_FULFILL' ORDER BY b.id""")
    return [json.loads(row) for row in rows.splitlines()]


def seed_activity(helper, port, count):
    helper.sql(f"""INSERT INTO tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status)
        VALUES({SKU},1,'parallel relay crash','isolated fixture',0,100,1,1);
      INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time)
        VALUES({SKU},{count},TIMESTAMPADD(HOUR,-1,NOW()),TIMESTAMPADD(DAY,1,NOW()));
      INSERT INTO tb_seckill_activity(voucher_id,total_stock) VALUES({SKU},{count})""")
    helper.login_tokens(SKU,count)
    helper.publish(SKU,port)


def submit_orders(port, count):
    orders = {}
    for i in range(count):
        token = f'p6-{SKU}-{i}'
        reply = recovery.request(port,'POST',f'/voucher-order/seckill/{SKU}',token)
        orders[str(reply['data'])] = token
    assert len(orders)==count,orders
    return orders


def prepare(helper, port, writeback_gap=False):
    # Delaying only the two fixture rows makes both eligible in the same relay batch.
    gate_predicate = "NEW.state='SENT'" if writeback_gap else (
        "NEW.state='SENDING' AND OLD.lease_owner=NEW.lease_owner")
    abort_writeback = "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated ack gap';" if writeback_gap else ''
    helper.sql(f"""CREATE TRIGGER p6_hold_new_relay_event BEFORE INSERT ON tb_business_outbox FOR EACH ROW
        SET NEW.next_attempt_at=IF(NEW.kind='SECKILL_FULFILL',
          TIMESTAMPADD(MINUTE,10,NOW()),NEW.next_attempt_at);
      DELIMITER $$
      CREATE TRIGGER p6_gate_relay_renew BEFORE UPDATE ON tb_business_outbox FOR EACH ROW
      BEGIN
        DECLARE acquired INT;
        DECLARE gate_name VARCHAR(64);
        IF OLD.kind='SECKILL_FULFILL' AND OLD.state='SENDING' AND {gate_predicate} THEN
          SET gate_name=CONCAT('p6_relay_lane_',MOD(NEW.aggregate_id,2));
          SET acquired=GET_LOCK(gate_name,120);
          IF acquired=1 THEN DO RELEASE_LOCK(gate_name); END IF;
          {abort_writeback}
        END IF;
      END$$""".replace('      DELIMITER','DELIMITER'))
    seed_activity(helper,port,2)
    orders = submit_orders(port,2)
    assert {int(order_id)%2 for order_id in orders} == {0,1},orders
    await_value(lambda:events(helper),lambda rows:len(rows)==2 and all(
        row['state']=='PENDING' for row in rows),15,'Both durable fulfillments did not materialize')
    return orders


def reconciled(value, orders):
    return (value['orders']==value['successfulReservations']==value['fulfillmentInbox']==len(orders)
        and value['databaseRemaining']==int(value['redisRemaining'])==0
        and value['duplicateOwners']==value['unfinishedFulfillmentEvents']==0
        and value['streamPendingGlobal']==value['globalOutboxUnfinished']==0
        and set(value['persistedIds'] or [])==set(orders))


def replay(helper, port, orders):
    replay_ids = []
    for order_id,token in orders.items():
        fields = recovery.pairs(helper.redis('HGETALL',f'seckill:request:{order_id}'))
        assert fields['orderId']==order_id and fields['voucherId']==str(SKU),fields
        replay_ids.append(helper.redis('XADD','stream.orders','*','id',order_id,
            'userId',fields['userId'],'voucherId',SKU))
        reply = recovery.request(port,'POST',f'/voucher-order/seckill/{SKU}',token)
        assert str(reply['data'])==order_id,reply
        status = recovery.request(port,'GET',f'/voucher-order/requests/{order_id}',token)
        assert status['data']['state']=='SUCCESS',status
    target = tuple(map(int,replay_ids[-1].split('-')))

    def observed():
        group = next(recovery.pairs(g) for g in helper.redis('XINFO','GROUPS','stream.orders')
            if recovery.pairs(g)['name']=='g1')
        seen = tuple(map(int,group['last-delivered-id'].split('-')))
        return seen>=target and helper.redis('XPENDING','stream.orders','g1')[0]==0

    await_value(observed,bool,30,'Replayed Redis Stream records were not acknowledged')
    return replay_ids


def experiment(helper, port, evidence):
    original = recovery.inspect_app(helper)
    runtime_args = json.loads(helper.command(['docker','inspect','--format','{{json .Args}}',
        recovery.APP],text=True).stdout)
    assert '--hmdp.mq.relay-workers=2' in runtime_args
    assert '--hmdp.mq.lease-seconds=30' in runtime_args
    evidence.update(runtimeArgs=runtime_args, originalProcess=original)
    orders = prepare(helper,port)
    evidence['acceptedOrderIds'] = list(orders)
    with RelayGate(helper):
        helper.sql(f"""UPDATE tb_business_outbox b JOIN tb_seckill_reservation r ON r.order_id=b.aggregate_id
          SET b.next_attempt_at=NOW() WHERE r.voucher_id={SKU} AND b.kind='SECKILL_FULFILL'""")
        evidence['blockedBeforeKill'] = await_value(lambda:blocked_lanes(helper),
            lambda x:x==list(GATES),20,'Both relay lanes were not held before the kill')
        before = events(helper)
        assert len(before)==2 and all(r['state']=='SENDING' and r['sent']==0 for r in before),before
        assert len({r['leaseOwner'] for r in before})==1,before
        evidence['beforeKillEvents'] = before
        value = helper.state(SKU,True)
        assert value['orders']==value['fulfillmentInbox']==0,value
        helper.command(['docker','kill','--signal=KILL',recovery.APP],text=True)
        stopped = recovery.inspect_app(helper)
        assert stopped['state']=='exited' and stopped['exitCode']==137 and not stopped['oomKilled'],stopped
        evidence['stoppedProcess'] = stopped
    await_value(lambda:blocked_lanes(helper),lambda x:not x,15,'Old database waiters did not exit')
    # Let any server-side renewal unwind fully before reading the abandoned lease.
    helper.sql(f"START TRANSACTION; SELECT id FROM tb_business_outbox WHERE id IN ({','.join(r['eventId'] for r in before)}) FOR UPDATE; COMMIT")
    abandoned = events(helper)
    evidence['abandonedEvents'] = abandoned
    assert [(r['eventId'],r['leaseOwner']) for r in abandoned]==[(r['eventId'],r['leaseOwner']) for r in before]
    assert all(r['state']=='SENDING' and r['sent']==0 for r in abandoned),abandoned

    with RelayGate(helper):
        helper.command(['docker','start',recovery.APP],text=True)
        recovery.wait_healthy(port)
        restarted = recovery.inspect_app(helper)
        assert restarted['containerId']==original['containerId'] and restarted['imageId']==original['imageId']
        assert restarted['startedAt']!=original['startedAt'] and restarted['state']=='running',restarted
        evidence['restartedProcess'] = restarted
        evidence['blockedAfterRestart'] = await_value(lambda:blocked_lanes(helper),
            lambda x:x==list(GATES),60,'Both relay lanes did not reclaim after lease expiry')
        reclaimed = events(helper)
        evidence['reclaimedEvents'] = reclaimed
        assert len({r['leaseOwner'] for r in reclaimed})==1,reclaimed
        for old,new in zip(abandoned,reclaimed):
            assert (new['eventId'],new['orderId'])==(old['eventId'],old['orderId']),(old,new)
            assert new['leaseOwner'] and new['leaseOwner']!=old['leaseOwner'],(old,new)
            assert new['state']=='SENDING' and new['sent']==0,(old,new)
            assert new['checkedAtEpochMs']>=old['leaseUntilEpochMs'],(old,new)
            assert new['leaseUntilEpochMs']-30000>=old['leaseUntilEpochMs'],(old,new)
    evidence['afterRecovery'] = await_value(lambda:helper.state(SKU,True),
        lambda value:reconciled(value,orders),60,'Recovered orders or Outbox did not reconcile')
    evidence['streamReplayIds'] = replay(helper,port,orders)
    final = helper.state(SKU,True)
    assert reconciled(final,orders),final
    done = events(helper)
    assert [(r['eventId'],r['orderId']) for r in done]==[(r['eventId'],r['orderId']) for r in abandoned]
    assert all(r['state']=='DONE' and r['leaseOwner'] is None for r in done),done
    evidence.update(final=final,finalEvents=done,passed=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--work-dir',required=True,type=Path)
    parser.add_argument('--run-id',required=True)
    parser.add_argument('--port',required=True,type=int)
    args = parser.parse_args()
    assert re.fullmatch(r'[a-f0-9]{32}',args.run_id) and args.port==18088
    helper = recovery.load_helpers()
    assert helper.sql('SELECT DATABASE()')=='hmdp_optimization_test'
    assert helper.sql('SELECT COUNT(*) FROM tb_business_outbox')=='0'
    evidence = {'passed':False}
    report = dict(runId=args.run_id,executionMode='packaged-jar-parallel-relay-recovery',
        faultPoint='both lanes blocked on lease renewal before broker send',
        replayScope='duplicate HTTP requests and Redis Stream records',cases=[evidence],passed=False)
    try:
        experiment(helper,args.port,evidence)
        report['passed'] = True
    finally:
        recovery.write(args.work_dir/'application.json',report)


if __name__ == '__main__':
    main()
