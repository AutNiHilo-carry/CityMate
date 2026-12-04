"""Stop the real isolated Redis, then verify safe rejection and retry reconciliation."""
import argparse
import http.client
import importlib.util
import json
from pathlib import Path
import re
import time


spec = importlib.util.spec_from_file_location(
    'relay', Path(__file__).with_name('verify-parallel-relay-crash.py'))
relay = importlib.util.module_from_spec(spec)
spec.loader.exec_module(relay)
recovery = relay.recovery
REDIS = recovery.PROJECT+'-redis-1'


def attempt(port, path, token, method='POST'):
    began = time.monotonic()
    connection = http.client.HTTPConnection('127.0.0.1',port,timeout=30)
    try:
        connection.request(method,path,headers={'authorization':token})
        reply = connection.getresponse()
        result = json.loads(reply.read())
        return dict(status=reply.status,body=result,seconds=time.monotonic()-began)
    finally:
        connection.close()


def redis_admission(helper):
    sku = relay.SKU
    return dict(stock=helper.redis('GET',f'seckill:stock:{sku}'),
        buyers=sorted(helper.redis('SMEMBERS',f'seckill:order:{sku}')),
        requests=recovery.pairs(helper.redis('HGETALL',f'seckill:requests:{sku}')))


def experiment(helper,port,evidence):
    app = recovery.inspect_app(helper)
    redis = recovery.inspect_component(helper,REDIS,'redis')
    assert redis['state']=='running' and redis['health']=='healthy',redis
    assert recovery.pairs(helper.redis('CONFIG','GET','appendonly'))=={'appendonly':'yes'}
    assert recovery.pairs(helper.redis('CONFIG','GET','appendfsync'))=={'appendfsync':'always'}
    redis_id = redis['containerId']
    evidence.update(originalApp=app,originalRedis=redis,redisPersistence='AOF always')
    relay.seed_activity(helper,port,2)
    orders = relay.submit_orders(port,1)
    original_order,original_token = next(iter(orders.items()))
    new_token = f'p6-{relay.SKU}-1'
    path = f'/voucher-order/seckill/{relay.SKU}'
    before = relay.await_value(lambda:helper.state(relay.SKU,True),lambda value:
        value['orders']==value['successfulReservations']==value['fulfillmentInbox']==1
        and value['globalOutboxUnfinished']==value['streamPendingGlobal']==0,
        60,'Preexisting order did not reconcile')
    assert set(before['persistedIds'])=={original_order},before
    assert before['databaseRemaining']==int(before['redisRemaining'])==1,before
    before_redis = redis_admission(helper)
    assert before_redis['requests']=={str(relay.SKU*10000):original_order},before_redis
    evidence.update(beforeOutage=before,beforeRedisAdmission=before_redis)

    helper.command(['docker','stop','--time','5',redis_id],text=True)
    stopped = recovery.inspect_component(helper,redis_id,'redis')
    assert stopped['state']=='exited',stopped
    evidence['stoppedRedis'] = stopped
    failure = attempt(port,path,new_token)
    evidence['newOrderResponseDuringOutage'] = failure
    assert failure['status']==503 and failure['seconds']<10,failure
    assert failure['body'].get('success') is False and failure['body'].get('data') is None,failure
    catalogue = attempt(port, '/voucher/catalog?shopId=1&size=20', new_token, method='GET')
    assert catalogue['status'] == 200 and catalogue['body'].get('success') is True,catalogue
    public_voucher = next(row for row in catalogue['body']['data'] if str(row['id'])==str(relay.SKU))
    assert public_voucher['availability']=='UNKNOWN' and public_voucher.get('stock') is None,public_voucher
    private_orders = attempt(port, '/voucher-order/mine', original_token, method='GET')
    assert private_orders['status']==503 and private_orders['body'].get('data') is None,private_orders
    limited_read = attempt(port, '/knowledge/search?query=rules', '', method='GET')
    assert limited_read['status']==503 and limited_read['body'].get('success') is False,limited_read
    evidence.update(publicVoucherDuringOutage=public_voucher,
        existingOrderReadDuringOutage=private_orders,rateLimitedReadDuringOutage=limited_read)
    during = recovery.persisted(helper,relay.SKU)
    assert during==dict(reservations=1,orders=1,fulfillments=1,
        fulfillmentInbox=1,databaseRemaining=1),during
    evidence['mysqlDuringOutage'] = during
    evidence['appDuringOutage'] = recovery.assert_same_app(helper,app)

    began = time.monotonic()
    helper.command(['docker','start',redis_id],text=True)
    restored = relay.await_value(lambda:recovery.inspect_component(helper,redis_id,'redis'),
        lambda value:value['state']=='running' and value['health']=='healthy',
        90,'Original Redis did not become healthy')
    assert restored['startedAt']!=redis['startedAt'],restored
    recovery.wait_healthy(port)
    after_redis = redis_admission(helper)
    assert after_redis==before_redis,(after_redis,before_redis)
    assert helper.state(relay.SKU,True)==before,before
    evidence.update(restoredRedis=restored,afterRedisAdmissionBeforeRetry=after_redis,
        secondsFromRedisStartRequestToReady=time.monotonic()-began)

    same = recovery.request(port,'POST',path,original_token)
    assert str(same['data'])==original_order,same
    new = recovery.request(port,'POST',path,new_token)
    new_order = str(new['data'])
    assert new_order!=original_order,new
    repeated = recovery.request(port,'POST',path,new_token)
    assert str(repeated['data'])==new_order,repeated
    orders[new_order] = new_token
    final = relay.await_value(lambda:helper.state(relay.SKU,True),lambda value:
        relay.reconciled(value,orders),60,'Retried order or inventory did not reconcile')
    evidence['appAfterRecovery'] = recovery.assert_same_app(helper,app)
    evidence.update(originalOrderId=original_order,retriedOrderId=new_order,
        repeatedRequestsReturnedSameIds=True,final=final,passed=True)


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
    report = dict(runId=args.run_id,executionMode='packaged-jar-redis-outage',
        faultPoint='dedicated Redis stopped before submitting a new HTTP admission request',
        cases=[evidence],passed=False)
    try:
        experiment(helper,args.port,evidence)
        report['passed'] = True
    finally:
        recovery.write(args.work_dir/'application.json',report)


if __name__ == '__main__':
    main()
