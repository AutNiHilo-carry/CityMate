"""Verify Outbox recovery from a real Broker stop while the application stays running."""
import argparse
import http.client
import importlib.util
import json
from pathlib import Path
import re
import time
from urllib.parse import urlencode


spec = importlib.util.spec_from_file_location(
    'relay', Path(__file__).with_name('verify-parallel-relay-crash.py'))
relay = importlib.util.module_from_spec(spec)
spec.loader.exec_module(relay)
recovery = relay.recovery
BROKER = recovery.PROJECT+'-rocketmq-1'
REQUESTS = 8
ALERT = 'BusinessEventsBacklog'


def monitoring_json(port,path):
    connection = http.client.HTTPConnection('127.0.0.1',port,timeout=4)
    try:
        connection.request('GET',path)
        response = connection.getresponse()
        if response.status==200:
            return json.loads(response.read())
    except (OSError,ValueError):
        pass
    finally:
        connection.close()
    return None


def prom_value(expression):
    result = monitoring_json(18089,'/api/v1/query?'+urlencode({'query':expression}))
    if result and result.get('status')=='success' and len(result['data']['result'])==1:
        return float(result['data']['result'][0]['value'][1])
    return None


def prom_alert(state):
    result = monitoring_json(18089,'/api/v1/alerts')
    return next((alert for alert in (result or {}).get('data',{}).get('alerts',[])
        if alert['labels']['alertname']==ALERT and alert['state']==state),None)


def alertmanager_alerts():
    return monitoring_json(18090,'/api/v2/alerts?'+urlencode({'filter':'alertname='+ALERT}))


def exhaust_retries(helper, event, broker_id):
    event_id = int(event['eventId'])
    attempt_trace = [event]
    for attempt in range(event['attempts'], 10):
        assert recovery.inspect_component(helper, broker_id, 'rocketmq')['state'] == 'exited'
        pending = relay.await_value(lambda: relay.events(helper), lambda rows:
            len(rows) == 1 and rows[0]['state'] == 'PENDING' and rows[0]['attempts'] == attempt,
            40, 'Expected pending fulfillment before advancing its retry time')[0]
        assert pending['eventId'] == event['eventId'] and pending['sent'] == 0, pending
        # Advance just this fixture's due time. The relay makes each real failed send itself.
        helper.sql(f"""UPDATE tb_business_outbox SET next_attempt_at=NOW(3)
            WHERE id={event_id} AND kind='SECKILL_FULFILL'
              AND state='PENDING' AND attempts={attempt}""")
        attempt_trace.append(relay.await_value(lambda: relay.events(helper), lambda rows:
            len(rows) == 1 and rows[0]['attempts'] >= attempt + 1,
            40, 'Relay did not record its next failed send')[0])
    final = attempt_trace[-1]
    assert final['state'] == 'REVIEW' and final['attempts'] == 10 and final['sent'] == 0, final
    assert final['leaseOwner'] is None, final
    return attempt_trace


def experiment(helper, port, evidence, verify_alerts=False, exhaust=False):
    request_count = 1 if exhaust else (220 if verify_alerts else REQUESTS)
    app = recovery.inspect_app(helper)
    runtime_args = json.loads(helper.command(['docker','inspect','--format','{{json .Args}}',
        recovery.APP],text=True).stdout)
    assert '--hmdp.mq.relay-workers=2' in runtime_args,runtime_args
    initial_broker = recovery.inspect_component(helper,BROKER,'rocketmq')
    assert initial_broker['state']=='running' and initial_broker['health']=='healthy',initial_broker
    broker_id = initial_broker['containerId']
    evidence.update(runtimeArgs=runtime_args,originalApp=app,originalBroker=initial_broker)
    if verify_alerts:
        relay.await_value(lambda:prom_value('up{job="hmdp"}'),lambda value:value==1,60,
            'Prometheus did not scrape the real application')
        relay.await_value(alertmanager_alerts,lambda value:value==[],60,
            'Alertmanager did not start with an empty backlog alert set')
        assert prom_value('hmdp_outbox_pending')==0
    relay.seed_activity(helper,port,request_count)
    helper.command(['docker','stop','--time','5',broker_id],text=True)
    stopped_at = time.monotonic()
    stopped = recovery.inspect_component(helper,broker_id,'rocketmq')
    assert stopped['state']=='exited',stopped
    evidence['stoppedBroker'] = stopped
    orders = relay.submit_orders(port,request_count)
    evidence['acceptedOrderIds'] = list(orders)
    retried = relay.await_value(lambda:relay.events(helper),lambda rows:
        len(rows)==request_count and all(row['attempts']>=1 for row in rows),
        90,'Every original fulfillment did not record a failed send')
    assert {r['orderId'] for r in retried}==set(orders),retried
    assert all(r['state'] in ('PENDING','SENDING') and r['sent']==0 for r in retried),retried
    assert any(r['state']=='PENDING' and r['nextAttemptEpochMs']>r['checkedAtEpochMs']
        for r in retried),retried
    evidence['eventsDuringOutage'] = retried
    during = helper.state(relay.SKU,True)
    assert during['orders']==during['fulfillmentInbox']==during['globalOutboxReview']==0,during
    assert during['unfinishedFulfillmentEvents']==during['globalOutboxUnfinished']==request_count,during
    assert during['databaseRemaining']==request_count and int(during['redisRemaining'])==0,during
    evidence['duringOutage'] = during
    evidence['appDuringOutage'] = recovery.assert_same_app(helper,app)

    if verify_alerts:
        evidence['prometheusPendingAlert'] = relay.await_value(lambda:prom_alert('pending'),bool,45,
            'Backlog did not enter Prometheus pending state')
        evidence['prometheusFiringAlert'] = relay.await_value(lambda:prom_alert('firing'),bool,170,
            'Backlog did not fire under the original rule')
        evidence['alertmanagerActive'] = relay.await_value(alertmanager_alerts,
            lambda alerts:bool(alerts) and any(a['status']['state']=='active' for a in alerts),
            45,'Alertmanager did not receive an active backlog alert')
        evidence['pendingMetricAtFiring'] = prom_value('hmdp_outbox_pending')
        assert evidence['pendingMetricAtFiring']>=request_count
        assert recovery.inspect_component(helper,broker_id,'rocketmq')['state']=='exited'

    if exhaust:
        trace = exhaust_retries(helper, retried[0], broker_id)
        order_id, token = next(iter(orders.items()))
        status_path = f'/voucher-order/requests/{order_id}'
        status = recovery.request(port, 'GET', status_path, token)
        assert status['data']['state'] == 'REVIEW', status
        review = helper.state(relay.SKU, True)
        assert review['orders'] == review['fulfillmentInbox'] == 0, review
        assert review['databaseRemaining'] == 1 and int(review['redisRemaining']) == 0, review
        assert review['globalOutboxReview'] == 1, review
        evidence.update(attemptTrace=trace, reviewBeforeRestart=review, reviewPerRequest=status)

    restore_at = time.monotonic()
    helper.command(['docker','start',broker_id],text=True)
    restored = relay.await_value(lambda:recovery.inspect_component(helper,broker_id,'rocketmq'),lambda b:
        b['state']=='running' and b['health']=='healthy',120,'Original Broker did not become healthy')
    assert restored['startedAt']!=initial_broker['startedAt'],restored
    evidence['restoredBroker'] = restored
    evidence['brokerStoppedSecondsBeforeStartRequest'] = restore_at-stopped_at
    if exhaust:
        # Leave the recovered broker healthy across multiple relay scans before operator replay.
        time.sleep(2)
        assert relay.events(helper)[0]['state'] == 'REVIEW'
        status = recovery.request(port, 'GET', status_path, token)
        assert status['data']['state'] == 'REVIEW', status
        evidence['reviewAfterBrokerHealthy'] = status
        recovery.request(port, 'POST', f'/ops/seckill/requests/{order_id}/retry', 'p6-jar-admin')
    final = relay.await_value(lambda:helper.state(relay.SKU,True),lambda value:
        relay.reconciled(value,orders),210 if verify_alerts else 120,
        'Order, inventory and global Outbox did not reconcile')
    evidence['startRequestToConfirmedDrainSeconds'] = time.monotonic()-restore_at
    evidence['appAfterRecovery'] = recovery.assert_same_app(helper,app)
    done = relay.events(helper)
    assert [(r['eventId'],r['orderId']) for r in done]==[(r['eventId'],r['orderId']) for r in retried]
    assert all(r['state']=='DONE' and r['leaseOwner'] is None for r in done),done
    if not exhaust:
        assert all(r['attempts']>=1 for r in done),done
    else:
        assert final['globalOutboxReview'] == 0, final
    for order_id,token in orders.items():
        status = recovery.request(port,'GET',f'/voucher-order/requests/{order_id}',token)
        assert status['data']['state']=='SUCCESS',status
    if verify_alerts:
        relay.await_value(lambda:(prom_value('hmdp_outbox_pending'),
            prom_value('hmdp_outbox_inflight'),prom_value('up{job="hmdp"}'),prom_alert('firing')),
            lambda v:v==(0,0,1,None),60,'Prometheus still fires or is missing healthy zero metrics')
        evidence['alertmanagerAfterDrain'] = relay.await_value(alertmanager_alerts,
            lambda alerts:alerts==[],130,'Alertmanager still reports the backlog alert')
        evidence['pendingMetricAfterDrain'] = prom_value('hmdp_outbox_pending')
        evidence['startRequestToAlertResolvedSeconds'] = time.monotonic()-restore_at
    evidence.update(final=final,finalEvents=done,passed=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--work-dir',required=True,type=Path)
    parser.add_argument('--run-id',required=True)
    parser.add_argument('--port',required=True,type=int)
    parser.add_argument('--verify-alerts',action='store_true')
    parser.add_argument('--exhaust-retries', action='store_true')
    args = parser.parse_args()
    if args.exhaust_retries and args.verify_alerts:
        parser.error('--exhaust-retries and --verify-alerts use different fixtures')
    assert re.fullmatch(r'[a-f0-9]{32}',args.run_id) and args.port==18088
    helper = recovery.load_helpers()
    assert helper.sql('SELECT DATABASE()')=='hmdp_optimization_test'
    assert helper.sql('SELECT COUNT(*) FROM tb_business_outbox')=='0'
    evidence = {'passed':False}
    report = dict(runId=args.run_id,executionMode='packaged-jar-broker-outage',
        faultPoint='dedicated RocketMQ Broker stopped before admission while the JAR stays running',
        cases=[evidence], retryDueTimeAccelerated=args.exhaust_retries, passed=False)
    try:
        experiment(helper, args.port, evidence, verify_alerts=args.verify_alerts,
            exhaust=args.exhaust_retries)
        report['passed'] = True
    finally:
        recovery.write(args.work_dir/'application.json',report)


if __name__ == '__main__':
    main()
