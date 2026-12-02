"""Verify Redis-accepted orders survive a real isolated MySQL stop and restart."""
import argparse
import importlib.util
from pathlib import Path
import re
import time


spec = importlib.util.spec_from_file_location(
    'relay', Path(__file__).with_name('verify-parallel-relay-crash.py'))
relay = importlib.util.module_from_spec(spec)
spec.loader.exec_module(relay)
recovery = relay.recovery
MYSQL = recovery.PROJECT+'-mysql-1'


def experiment(helper,port,evidence):
    app = recovery.inspect_app(helper)
    database = recovery.inspect_component(helper,MYSQL,'mysql')
    assert database['state']=='running' and database['health']=='healthy',database
    database_id = database['containerId']
    evidence.update(originalApp=app,originalMysql=database)
    relay.seed_activity(helper,port,2)
    orders = relay.submit_orders(port,1)
    first_id = next(iter(orders))
    before = relay.await_value(lambda:helper.state(relay.SKU,True),lambda value:
        value['orders']==value['successfulReservations']==value['fulfillmentInbox']==1
        and value['globalOutboxUnfinished']==value['streamPendingGlobal']==0,
        60,'First order did not reconcile')
    assert before['databaseRemaining']==int(before['redisRemaining'])==1,before
    assert set(before['persistedIds'])=={first_id},before
    evidence['beforeOutage'] = before

    helper.command(['docker','stop','--time','10',database_id],text=True)
    stopped_at = time.monotonic()
    stopped = recovery.inspect_component(helper,database_id,'mysql')
    assert stopped['state']=='exited',stopped
    evidence['stoppedMysql'] = stopped
    token = f'p6-{relay.SKU}-1'
    path = f'/voucher-order/seckill/{relay.SKU}'
    new_order = str(recovery.request(port,'POST',path,token)['data'])
    assert new_order!=first_id,new_order
    fields = recovery.pairs(helper.redis('HGETALL',f'seckill:request:{new_order}'))
    assert fields['state']=='PROCESSING' and fields['orderId']==new_order,fields
    assert fields['voucherId']==str(relay.SKU) and fields['userId']==str(relay.SKU*10000+1),fields
    assert helper.redis('GET',f'seckill:stock:{relay.SKU}')=='0'
    assert helper.redis('HGET',f'seckill:requests:{relay.SKU}',fields['userId'])==new_order
    stream_id = fields['streamIds']
    assert re.fullmatch(r'\d+-\d+',stream_id),fields
    def pending_record():
        return helper.redis('XPENDING','stream.orders','g1',stream_id,stream_id,1)

    pending = relay.await_value(pending_record,lambda rows:bool(rows) and rows[0][0]==stream_id,
        20,'The exact Redis Stream message did not enter the pending list')
    original_record = recovery.stream_record(helper,new_order)
    assert original_record['recordId']==stream_id,original_record
    assert recovery.inspect_component(helper,database_id,'mysql')['state']=='exited'
    evidence.update(acceptedWhileMysqlStopped=new_order,redisRequest=fields,
        streamPendingDuringOutage=pending,streamRecord=original_record,
        appDuringOutage=recovery.assert_same_app(helper,app))

    def failed_delivery_log():
        logs = helper.command(['docker','logs','--tail','1200',recovery.APP],
            encoding='utf-8',errors='replace')
        marker = f'订单消息 {stream_id} 执行失败'
        return next((line for line in (logs.stdout+logs.stderr).splitlines() if marker in line),'')

    evidence['deliveryFailureWhileMysqlStopped'] = relay.await_value(failed_delivery_log,bool,60,
        'No database delivery failure was observed for the original Stream message')
    evidence['streamPendingAfterFailure'] = pending_record()
    assert evidence['streamPendingAfterFailure'][0][0]==stream_id
    assert recovery.inspect_component(helper,database_id,'mysql')['state']=='exited'

    restore_at = time.monotonic()
    helper.command(['docker','start',database_id],text=True)
    restored = relay.await_value(lambda:recovery.inspect_component(helper,database_id,'mysql'),
        lambda b:b['state']=='running' and b['health']=='healthy',
        90,'Original MySQL did not become healthy')
    assert restored['startedAt']!=database['startedAt'],restored
    orders[new_order] = token
    final = relay.await_value(lambda:helper.state(relay.SKU,True),lambda value:
        relay.reconciled(value,orders),150,'Original order did not recover automatically')
    evidence.update(restoredMysql=restored,finalBeforeHttpRetries=final,
        stoppedSecondsBeforeStartRequest=restore_at-stopped_at,
        startRequestToConfirmedDrainSeconds=time.monotonic()-restore_at)
    for order_id,order_token in orders.items():
        assert str(recovery.request(port,'POST',path,order_token)['data'])==order_id
    assert relay.reconciled(helper.state(relay.SKU,True),orders)
    done = relay.events(helper)
    assert len(done)==2 and {r['orderId'] for r in done}==set(orders),done
    assert all(r['state']=='DONE' and r['leaseOwner'] is None for r in done),done
    evidence.update(appAfterRecovery=recovery.assert_same_app(helper,app),
        finalEvents=done,repeatedRequestsReturnedSameIds=True,passed=True)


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
    report = dict(runId=args.run_id,executionMode='packaged-jar-mysql-outage',
        faultPoint='MySQL stopped before a new Redis-backed seckill admission',
        cases=[evidence],passed=False)
    try:
        experiment(helper,args.port,evidence)
        report['passed'] = True
    finally:
        recovery.write(args.work_dir/'application.json',report)


if __name__ == '__main__':
    main()
