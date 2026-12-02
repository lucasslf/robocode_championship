from pytest import fail

from robot_service.api.robot import _validate_new_robot_data


class TestRobotService:

    def test_validate_robot_data_name_is_optional(self):
        # Name is inferred from the jar; only the jar is required.
        _validate_new_robot_data({}, {'file': 'adsdsd'})

    def test_validate_robot_data_file_is_required(self):
        data = {}
        files = {'photo': 'adsdsd'}
        try:
            _validate_new_robot_data(data, files)
        except Exception as e:
            assert str(e) == 'Robot jar file is required'
        else:
            fail('Did not raise Exception')
