"""Verify duplicate RocketMQ delivery after both relay lanes crash before SENT writeback."""
import argparse
import http.client
import importlib.util
import json
from pathlib import Path
import re


spec = importlib.util.spec_from_file_location(
    'relay', Path(__file__).with_name('verify-parallel-relay-crash.py'))
relay = importlib.util.module_from_spec(spec)
spec.loader.exec_module(relay)
recovery = relay.recovery


def metrics(port):
    connection = http.client.HTTPConnection('127.0.0.1',port,timeout=4)
    try:
        connection.request('GET','/actuator/prometheus',
            headers={'Authorization':'Bearer p6-profile-local-only'})
        response = connection.getresponse()
        assert response.status==200,response.status
        lines = response.read().decode('utf-8').splitlines()
    finally:
        connection.close()
    wanted = {'hmdp_mq_broker_accepted_total',
        'hmdp_mq_consumptions_total{group="fulfillment",result="success",}',
        'hmdp_mq_consumptions_total{group="fulfillment",result="duplicate",}'}
    return {key:float(value) for line in lines if ' ' in line
        for key,value in [line.rsplit(' ',1)] if key in wanted}


def inspect_consumer_enabled(helper, expected):
    env = json.loads(helper.command(['docker','inspect','--format','{{json .Config.Env}}',
        recovery.APP],text=True).stdout)
    assert f'HMDP_MQ_CONSUMER_ENABLED={str(expected).lower()}' in env


def restore_consumers(helper, folder, port):
    override = folder/'compose.consumer.yml'
    override.write_text("services:\n  app:\n    environment:\n      HMDP_MQ_CONSUMER_ENABLED: 'true'\n",
        encoding='utf-8')
    compose = Path(__file__).resolve().parents[1]/'dev/docker-compose.test.yml'
    helper.command(['docker','compose','-p',recovery.PROJECT,'-f',str(compose),
        '-f',str(folder/'compose.runtime.yml'),'-f',str(override),
        'up','-d','--no-deps','--force-recreate','app'],text=True)
    recovery.wait_healthy(port)
    inspect_consumer_enabled(helper,True)
    return recovery.inspect_app(helper)


def experiment(helper, folder, port, evidence):
    original = recovery.inspect_app(helper)
    inspect_consumer_enabled(helper,False)
    evidence['originalProcess'] = original
    orders = relay.prepare(helper,port,writeback_gap=True)
    evidence['acceptedOrderIds'] = list(orders)
    with relay.RelayGate(helper):
        helper.sql(f"""UPDATE tb_business_outbox b JOIN tb_seckill_reservation r ON r.order_id=b.aggregate_id
          SET b.next_attempt_at=NOW() WHERE r.voucher_id={relay.SKU} AND b.kind='SECKILL_FULFILL'""")
        evidence['blockedWritebacks'] = relay.await_value(lambda:relay.blocked_lanes(helper),
            lambda x:x==list(relay.GATES),20,'Both lanes did not block in SENT writeback')
        evidence['originalBrokerMetrics'] = metrics(port)
        assert evidence['originalBrokerMetrics'].get('hmdp_mq_broker_accepted_total')==2
        before = relay.events(helper)
        assert len(before)==2 and all(r['state']=='SENDING' and r['sent']==0 for r in before),before
        evidence['beforeKillEvents'] = before
        value = helper.state(relay.SKU,True)
        assert value['orders']==value['fulfillmentInbox']==0,value
        helper.command(['docker','kill','--signal=KILL',recovery.APP],text=True)
        stopped = recovery.inspect_app(helper)
        assert stopped['state']=='exited' and stopped['exitCode']==137 and not stopped['oomKilled'],stopped
        evidence['stoppedProcess'] = stopped

    relay.await_value(lambda:relay.blocked_lanes(helper),lambda x:not x,15,'Old writeback waiters remained')
    helper.sql('DROP TRIGGER p6_gate_relay_renew')
    abandoned = relay.events(helper)
    evidence['abandonedEvents'] = abandoned
    assert [(r['eventId'],r['leaseOwner']) for r in abandoned]==[(r['eventId'],r['leaseOwner']) for r in before]
    assert all(r['state']=='SENDING' and r['sent']==0 for r in abandoned),abandoned
    helper.command(['docker','start',recovery.APP],text=True)
    recovery.wait_healthy(port)
    inspect_consumer_enabled(helper,False)
    restarted = recovery.inspect_app(helper)
    assert restarted['containerId']==original['containerId'] and restarted['imageId']==original['imageId']
    assert restarted['startedAt']!=original['startedAt'],restarted
    evidence['restartedProcess'] = restarted
    republished = relay.await_value(lambda:relay.events(helper),lambda rows:
        len(rows)==2 and all(row['state']=='SENT' for row in rows),65,'Reclaimed events did not republish')
    evidence['republishedEvents'] = republished
    evidence['republishedBrokerMetrics'] = metrics(port)
    assert evidence['republishedBrokerMetrics'].get('hmdp_mq_broker_accepted_total')==2
    for old,new in zip(abandoned,republished):
        assert (new['eventId'],new['orderId'])==(old['eventId'],old['orderId']),(old,new)
        assert new['sentAtEpochMs']>=old['leaseUntilEpochMs'],(old,new)
    value = helper.state(relay.SKU,True)
    assert value['orders']==value['fulfillmentInbox']==0,value
    evidence['beforeConsumers'] = value

    started_consumers = restore_consumers(helper,folder,port)
    assert started_consumers['imageId']==original['imageId'],started_consumers
    evidence['consumerProcess'] = started_consumers
    duplicate_key = 'hmdp_mq_consumptions_total{group="fulfillment",result="duplicate",}'
    success_key = 'hmdp_mq_consumptions_total{group="fulfillment",result="success",}'
    evidence['consumerMetrics'] = relay.await_value(lambda:metrics(port),
        lambda m:m.get(duplicate_key,0)>=2 and m.get(success_key)==2,
        60,'Consumer did not observe two duplicate fulfillment messages')
    final = relay.await_value(lambda:helper.state(relay.SKU,True),
        lambda value:relay.reconciled(value,orders),60,'Final inventory and Outbox did not reconcile')
    done = relay.events(helper)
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
    report = dict(runId=args.run_id,executionMode='packaged-jar-parallel-relay-ack-gap',
        faultPoint='Broker accepted both events and both SENT writebacks blocked',
        consumerControl='disabled through the crash and republication, enabled for real broker replay',
        cases=[evidence],passed=False)
    try:
        experiment(helper,args.work_dir,args.port,evidence)
        report['passed'] = True
    finally:
        recovery.write(args.work_dir/'application.json',report)


if __name__ == '__main__':
    main()
